package com.seldomsolemn.disconnect;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/** The chat screen: conversation, composer, the list of chats in a side drawer. */
public final class MainActivity extends Activity implements MessageView.Host, Voice.Listener {

    /** A reply that the server is writing right now. */
    static final class Live {
        long messageId;
        int seq, done, total;
        String phase = "";
        final StringBuilder content = new StringBuilder(), reasoning = new StringBuilder();
        long since, thinkStart, thinkEnd;
        boolean thinkTimed = true;
        boolean onPhone; // written by the model on the phone
        /** The reply has said that its answer stays as it is from here on ({"t": "final"}): it can be read aloud. */
        boolean settled;
        MessageView view;
        AtomicBoolean cancel;
        /** Tool calls finished so far in this reply, and the one being made right now (or null). */
        JSONArray searches = new JSONArray();
        JSONObject running;
        /** The call the model is waiting to be allowed to make (or null), and its number. */
        JSONObject asking;
        int askIndex = -1;
        /** What a call was asked with (the code, the arguments), by its number: the last event of a call leaves it out. */
        final Map<Integer, String> details = new HashMap<>();
        long askSince, waited; // time spent waiting for your answer does not count as thinking
    }

    /**
     * The conversation's scroll view. It keeps the end in view while a reply grows ("following"), and only the
     * reader stops that: by dragging or flinging towards earlier messages. Where the view happens to be scrolled
     * says nothing about it, so a code block or a tool card that makes the conversation much taller at once changes
     * nothing. Arriving back at the end, however that happens, follows again.
     */
    static class ChatScroll extends ScrollView {
        private final int slop; // how far from the end still counts as at the end, and how far a drag must go to leave it
        private boolean following = true, touching, coasting, wheel, behind;
        private int downY, tall;
        /** Run when following starts or stops: the button that goes to the newest message shows and hides with it. */
        Runnable changed;

        ChatScroll(Context c) {
            super(c);
            slop = Ui.dp(c, 28);
        }

        boolean following() {
            return following;
        }

        private void set(boolean on) {
            if (following == on) return;
            following = on;
            if (changed != null) changed.run();
        }

        /** Where the view is scrolled when the end of the conversation is at its lower edge. */
        private int end() {
            if (getChildCount() == 0) return 0;
            return Math.max(0, getChildAt(0).getHeight() - (getHeight() - getPaddingTop() - getPaddingBottom()));
        }

        /** The view's own scroller (a fling, the glide to the end) has come to rest: nothing has moved for a moment. */
        private final Runnable rest = () -> {
            coasting = false;
            settle();
        };

        private void coast() {
            coasting = true;
            removeCallbacks(rest);
            postDelayed(rest, 200);
        }

        /**
         * Puts the end of the conversation in view, when it is being followed and the reader's hand is off it.
         * A finger on the screen or a scroll that is still running is never interrupted: this is done when it is over.
         */
        void settle() {
            settle(false);
        }

        /**
         * {@code glide}: the reply grew by a little. The view then moves after the end in small steps, one a frame, so
         * that the lines rise evenly although new text comes in pieces. A long way is taken at once.
         */
        private void settle(boolean glide) {
            if (!following) return;
            if (touching || coasting) {
                behind = true;
                return;
            }
            behind = false;
            int end = end(), far = end - getScrollY();
            if (glide && far > 0 && far < getHeight() && Motion.on()) {
                if (!gliding) {
                    gliding = true;
                    glidedAt = SystemClock.uptimeMillis();
                    postOnAnimation(step);
                }
                return;
            }
            gliding = false;
            if (far != 0) scrollTo(0, end);
        }

        private boolean gliding;
        private long glidedAt;
        private final Runnable step = new Runnable() {
            @Override
            public void run() {
                if (!gliding) return;
                int far = end() - getScrollY();
                if (!following || touching || coasting || far <= 0) {
                    gliding = false;
                    if (far != 0) settle(false);
                    return;
                }
                long now = SystemClock.uptimeMillis();
                double share = 1 - Math.exp(-Math.min(64, Math.max(1, now - glidedAt)) / 85.0); // the same speed at 60 and at 120 frames a second
                glidedAt = now;
                scrollTo(0, getScrollY() + Math.max(1, (int) Math.round(far * share)));
                postOnAnimation(this);
            }
        };

        /** Something in the conversation is opened or closed by hand: what the reader looks at stays where it is. */
        void stay() {
            gliding = false;
            set(false); // a view that is at its end after that follows again (onLayout)
        }

        /** Follow the end again and go there: at once, or ({@code glide}) in a short scroll. */
        void follow(boolean glide) {
            set(true);
            if (glide && isLaidOut() && !touching) {
                coast(); // the view's own scroller takes it there, which also ends a fling that is still running
                smoothScrollTo(0, end());
            } else {
                settle();
            }
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                touching = true; // the view stops its own scroller when it is touched
                coasting = false;
                removeCallbacks(rest);
                downY = getScrollY();
            }
            boolean used = super.dispatchTouchEvent(e);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                touching = false;
                if (behind) settle(); // the reply grew under the finger
            }
            return used;
        }

        @Override
        public void fling(int velocityY) {
            if (velocityY < 0) {
                if (canScrollVertically(-1)) set(false); // thrown towards earlier messages
            } else if (following) {
                return; // thrown towards the end while following it: there is nowhere further to go
            }
            coast();
            super.fling(velocityY);
        }

        @Override
        public boolean dispatchGenericMotionEvent(MotionEvent e) {
            wheel = true; // a mouse wheel or a trackpad scrolls without a touch
            try {
                return super.dispatchGenericMotionEvent(e);
            } finally {
                wheel = false;
            }
        }

        @Override
        public boolean performAccessibilityAction(int action, Bundle arguments) {
            // a screen reader's "scroll back" is the reader going to earlier messages as well
            if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD || action == android.R.id.accessibilityActionScrollUp) set(false);
            return super.performAccessibilityAction(action, arguments);
        }

        @Override
        protected void onScrollChanged(int x, int y, int oldX, int oldY) {
            super.onScrollChanged(x, y, oldX, oldY);
            if (y < oldY) {
                // only the reader's own hand leaves the end: a drag of some length, or the wheel
                if (touching && downY - y > slop || wheel) set(false);
            } else if (y > oldY && y >= end() - slop) {
                set(true);
            }
            if (coasting) coast();
        }

        @Override
        protected void onLayout(boolean moved, int l, int t, int r, int b) {
            super.onLayout(moved, l, t, r, b);
            // the conversation grew, or the keyboard took or gave back room
            boolean resized = b - t != tall;
            tall = b - t;
            if (following) settle(!resized);
            else if (!touching && !coasting && getScrollY() >= end()) post(() -> { if (getScrollY() >= end()) set(true); });
        }
    }

    /** The message box. Back puts the list of commands away first, and the keyboard stays up. */
    static final class Box extends EditText {
        interface Back {
            boolean taken();
        }

        Back back;
        private boolean held;

        Box(Context c) {
            super(c);
        }

        @Override
        public boolean onKeyPreIme(int keyCode, KeyEvent event) {
            if (keyCode == KeyEvent.KEYCODE_BACK && back != null) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    held = back.taken();
                    if (held) return true;
                } else if (event.getAction() == KeyEvent.ACTION_UP && held) {
                    held = false;
                    return true;
                }
            }
            return super.onKeyPreIme(keyCode, event);
        }
    }

    static final String[][] EFFORTS = {{"none", "Off"}, {"minimal", "Minimal"}, {"low", "Low"}, {"medium", "Medium"},
            {"high", "High"}, {"xhigh", "Extra high"}, {"max", "Maximum"}};

    App app;
    Api api;
    Prefs prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean ready, started, reachable = true;

    // what is open
    String chatId;
    JSONObject chat;
    final List<Msg> messages = new ArrayList<>();
    JSONObject status;
    Runnable modelSheet; // repaints the model sheet while it is open
    JSONArray prompts = new JSONArray(); // saved prompts: [{"name", "text"}], kept on the server
    /** Whether the server lets chats search the web, and the service the search terms go to. */
    boolean webAvailable;
    String webService = "";
    /** The sources of tools the server has (GET /api/tools), and the modes a new chat starts with. */
    JSONArray sources = new JSONArray();
    JSONObject toolsDefault = new JSONObject();
    /** What the model is told of the phone's position, in every chat: "place" (nearest town, time zone) or "exact". */
    String locationDetail = "place";
    private JSONObject pendingTools; // the choice for a chat that is not on the server yet; null: the default for new chats
    Runnable toolsSheet; // repaints the tools sheet while it is open
    String pendingSkill; // a skill whose instructions go along with the next message
    /** Messages waiting for the reply in progress to end: [{"id", "content", "steer", "attachments"}]. */
    JSONArray queue = new JSONArray();
    private LinearLayout queueBox;
    private ImageView queueButton;
    private List<Attach> files; // text files waiting to go with the next message
    private static final int REQ_ATTACH = 7, REQ_NOTIFY = 8, REQ_IMPORT = 9, REQ_MIC = 10;
    Runnable voiceSheet; // repaints the voice sheet while it is open
    /**
     * Reading aloud. A message that was spoken is answered aloud. From when one is sent, {@code speakChat} is its
     * chat, {@code speakText} what was said and {@code speakAfter} the newest message there was at that moment: a
     * reply that begins after it and answers a spoken message is the one to read, {@code speakId}. A reply that was
     * being written when you spoke is not: your message takes its place. Typing a message ends all of it.
     */
    private long speakId = -1, speakAfter = -1;
    private String speakChat, speakText;
    private ImageView micButton;
    private TextView voiceLine;
    private int micLook = -1, sendLook = -1;
    private JSONArray chats = new JSONArray();
    private JSONArray serverChats = new JSONArray(); // the server's part of the list; the chats kept on the phone join it
    /** No session with the server (never set up, or signed out) while a model on the phone keeps the app usable. */
    private boolean needSignIn;
    Runnable phoneSection; // repaints the phone's part of the model sheet while it is open
    private Live live;
    private long editing = -1;
    private int editingFiles;
    private boolean sending;
    private int epoch; // goes up when another chat is opened; late answers for the old one are dropped

    // views
    private FrameLayout root;
    private LinearLayout drawer, list, chatRows, notice, composer, empty, fileBox;
    private SlashMenu slash;
    private View scrim, stateDot;
    private ChatScroll scroll;
    private TextView title, stateLine, emptySub, emptyStart, contextText;
    private LinearLayout main, effortView, toolsView, contextView;
    private Ring contextRing;
    private ImageView callButton, freshButton, moreButton;
    private String chatFilter = "", beforeEdit = "", noticeShown;
    private EditText input;
    private ImageView sendButton, attachButton, jump;
    private final Map<Long, MessageView> views = new HashMap<>();
    private EditText chatSearch;
    private boolean drawerOpen, renderQueued;
    private long renderGap = 70;

    // ---------------------------------------------------------------------------------------------
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        Configuration look = Theme.override(base);
        if (look != null) applyOverrideConfiguration(look);
    }

    /** What is on the screen, handed to the activity that takes this one's place when the theme changes. */
    private static final class Kept {
        JSONObject chat, status, toolsDefault, pendingTools;
        JSONArray prompts, sources, serverChats, queue;
        List<Msg> messages;
        String chatId, pendingSkill, text, webService, locationDetail;
        long editing;
        int editingFiles;
        boolean webAvailable, autoCompact, reachable, live;
    }

    @Override
    public Object onRetainNonConfigurationInstance() {
        if (!ready) return null;
        Kept k = new Kept();
        k.chat = chat;
        k.status = status;
        k.toolsDefault = toolsDefault;
        k.pendingTools = pendingTools;
        k.prompts = prompts;
        k.sources = sources;
        k.serverChats = serverChats;
        k.queue = queue;
        k.messages = new ArrayList<>(messages);
        k.chatId = chatId;
        k.pendingSkill = pendingSkill;
        k.text = input.getText().toString();
        k.webService = webService;
        k.locationDetail = locationDetail;
        k.editing = editing;
        k.editingFiles = editingFiles;
        k.webAvailable = webAvailable;
        k.autoCompact = autoCompact;
        k.reachable = reachable;
        k.live = live != null;
        return k;
    }

    private void take(Kept k) {
        chat = k.chat;
        status = k.status;
        toolsDefault = k.toolsDefault;
        pendingTools = k.pendingTools;
        prompts = k.prompts;
        sources = k.sources;
        serverChats = k.serverChats;
        queue = k.queue;
        if (!k.live) messages.addAll(k.messages); // a reply that is being written comes back with its chat in a moment
        chatId = k.chatId;
        pendingSkill = k.pendingSkill;
        webService = k.webService;
        locationDetail = k.locationDetail;
        editing = k.editing;
        editingFiles = k.editingFiles;
        webAvailable = k.webAvailable;
        autoCompact = k.autoCompact;
        reachable = k.reachable;
    }

    private static boolean reopenLook;
    private static Bitmap look;

    @Override
    protected void onDestroy() {
        Sheets.closeAll();
        super.onDestroy();
    }

    /** Another theme was chosen: the screen is made again in it, with the choice still open. */
    void showInTheme() {
        if (look != null || reopenLook) return;
        reopenLook = true;
        Sheets.hold();
        View decor = getWindow().getDecorView();
        // the screen is made again, which takes a moment: a picture of it as it was stands there meanwhile
        decor.postDelayed(() -> {
            if (!alive()) {
                reopenLook = false;
                return;
            }
            look = Bitmap.createBitmap(Math.max(1, decor.getWidth()), Math.max(1, decor.getHeight()), Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(look);
            decor.draw(canvas);
            Sheets.draw(canvas);
            cover();
            decor.postDelayed(Sheets::closeAll, 50); // once the picture is on the screen
            decor.postDelayed(this::recreate, 80);
        }, 50);
    }

    /** Puts the picture over everything in this window. */
    private View cover() {
        ImageView cover = new ImageView(this);
        cover.setScaleType(ImageView.ScaleType.FIT_XY);
        cover.setImageBitmap(look);
        ((ViewGroup) getWindow().getDecorView()).addView(cover, new ViewGroup.LayoutParams(Ui.MATCH, Ui.MATCH));
        return cover;
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Theme.apply(this, true);
        app = (App) getApplication();
        api = app.api;
        prefs = app.prefs;
        files = app.files;
        if (prefs.server().isEmpty() || prefs.cookie() == null) {
            // without a session there is still the model on the phone, once one is there
            if (!OfflineGate.usableWithoutSession(!app.phone.models.installed().isEmpty(), prefs.offline())) {
                openSetup(null);
                return;
            }
            needSignIn = true;
        }
        buildUi();
        ready = true;
        if (saved != null) chatId = saved.getString("chat");
        String fromNotice = takeChatExtra(getIntent());
        if (fromNotice != null) chatId = fromNotice;
        Kept kept = (Kept) getLastNonConfigurationInstance();
        if (kept != null) take(kept);
        if (kept == null) restoreDraft();
        else setInput(kept.text);
        renderAll();
        if (reopenLook) {
            reopenLook = false;
            Sheets.still = true; // they were open already: nothing slides in again
            Sheets.settings(this);
            Sheets.appearance(this);
            Sheets.still = false;
            if (look != null) {
                View cover = cover();
                look = null;
                cover.postDelayed(() -> ((ViewGroup) cover.getParent()).removeView(cover), 80);
            }
        }
        handleShare(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!ready) return;
        String fromNotice = takeChatExtra(intent);
        if (fromNotice != null && !fromNotice.equals(chatId)) openChat(fromNotice);
        handleShare(intent);
    }

    /** The chat to open when the app was started from a "reply ready" notification. */
    private static String takeChatExtra(Intent intent) {
        String id = intent == null ? null : intent.getStringExtra("chat");
        if (id != null) intent.removeExtra("chat");
        return id;
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("chat", chatId);
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!ready) return;
        started = true;
        api.signedOut = this::signedOut;
        ReplyService.stop(this);
        BubbleService.hide(this); // its chat is in the list here
        app.phone.screen(true);
        app.phone.changed = this::phoneChanged;
        app.phone.models.changed = () -> {
            if (phoneSection != null && alive()) phoneSection.run();
        };
        app.voice.attach(this);
        app.voice.files.store.changed = this::voiceChanged;
        if (voiceSheet != null) voiceSheet.run(); // back from the voices page: the voice chosen there
        PhoneService.seen(this);
        renderStatus();
        resync();
        refreshChats();
        if (!needSignIn) {
            loadPrompts();
            app.phone.models.refresh(null);
            if (app.voice.possible()) app.voice.files.store.refresh(null); // the server may have voice files of its own
        }
        pollStatus();
        ui.removeCallbacks(ticker);
        ui.postDelayed(ticker, 1000);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!ready) return;
        started = false;
        api.signedOut = null;
        app.phone.screen(false); // a reply the phone finishes from here on, or a question it has, gets a notification
        app.phone.changed = null;
        app.phone.models.changed = null;
        app.voice.detach(this); // off the screen nothing is heard and nothing is read aloud
        app.voice.files.store.changed = null;
        saveDraft();
        if (live != null && live.asking == null && chatId != null && !isFinishing() && !isChangingConfigurations() && !app.phone.writing(chatId)) {
            // keep watching from a small service, so a notification can say when the reply is done
            ReplyService.watch(this, chatId, chat == null ? "" : chat.optString("title"), live.seq);
        }
        stopFollowing();
        ui.removeCallbacks(poller);
        ui.removeCallbacks(ticker);
    }

    @Override
    public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (!ready) return;
        applyWidth();
        views.clear();
        renderAll();
    }

    @Override
    public void onBackPressed() {
        if (drawerOpen) closeDrawer();
        else if (slash.shown()) slash.dismiss();
        else if (editing >= 0) cancelEdit();
        else super.onBackPressed();
    }

    /** Text or text files shared from another app start a new chat with them in the message box. */
    private void handleShare(Intent intent) {
        if (intent == null) return;
        boolean one = Intent.ACTION_SEND.equals(intent.getAction()), many = Intent.ACTION_SEND_MULTIPLE.equals(intent.getAction());
        if (!one && !many) return;
        CharSequence shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT);
        List<Uri> uris = new ArrayList<>();
        if (many) {
            List<Uri> all = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (all != null) uris.addAll(all);
        } else {
            Uri single = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (single != null) uris.add(single);
        }
        intent.setAction(Intent.ACTION_MAIN);
        if ((shared == null || shared.length() == 0) && uris.isEmpty()) return;
        newChat();
        if (shared != null && shared.length() > 0) {
            input.setText(shared);
            input.setSelection(input.length());
        }
        if (!uris.isEmpty()) attach(uris);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQ_IMPORT && result == RESULT_OK && data != null && data.getData() != null && ready) {
            app.phone.models.importFile(data.getData());
            return;
        }
        if (request != REQ_ATTACH || result != RESULT_OK || data == null || !ready) return;
        List<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        for (int i = 0; clip != null && i < clip.getItemCount(); i++) {
            if (clip.getItemAt(i).getUri() != null) uris.add(clip.getItemAt(i).getUri());
        }
        if (uris.isEmpty() && data.getData() != null) uris.add(data.getData());
        attach(uris);
    }

    private void pickFiles() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(pick, REQ_ATTACH);
        } catch (RuntimeException e) {
            Ui.toast(this, "This phone has no file picker.");
        }
    }

    /** A model file that is already on the phone, picked with Android's file picker. */
    void importModel() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try {
            startActivityForResult(pick, REQ_IMPORT);
        } catch (RuntimeException e) {
            Ui.toast(this, "This phone has no file picker.");
        }
    }

    /** Reads the picked files off the main thread and puts the usable ones above the message box. */
    private void attach(List<Uri> uris) {
        Context context = getApplicationContext();
        new Thread(() -> {
            List<Attach> read = new ArrayList<>();
            List<String> problems = new ArrayList<>();
            for (Uri uri : uris) {
                try {
                    read.add(Attach.read(context, uri));
                } catch (Attach.Refused refused) {
                    problems.add(refused.getMessage());
                }
            }
            ui.post(() -> {
                long chars = 0;
                for (Attach f : files) chars += f.text.length();
                for (Attach f : read) {
                    if (files.size() >= Attach.MAX_FILES) {
                        problems.add("At most " + Attach.MAX_FILES + " files can go with one message.");
                        break;
                    }
                    if (chars + f.text.length() > Attach.MAX_TOTAL_CHARS) {
                        problems.add(f.name + " does not fit: the files together are too large.");
                        continue;
                    }
                    chars += f.text.length();
                    files.add(f);
                }
                if (!alive()) return;
                if (!problems.isEmpty()) Ui.toast(this, problems.get(0) + (problems.size() > 1 ? " (and " + (problems.size() - 1) + " more)" : ""));
                renderFiles();
                renderComposer();
            });
        }).start();
    }

    boolean alive() {
        return !isFinishing() && !isDestroyed();
    }

    int dp(float value) {
        return Ui.dp(this, value);
    }

    // ---------------------------------------------------------------------------------------------
    // building the screen
    /** A finger that moves sideways opens the list of chats from the left edge, and closes it from anywhere. */
    private final class Root extends FrameLayout {
        private final int slop = android.view.ViewConfiguration.get(MainActivity.this).getScaledPagingTouchSlop();
        private float downX, downY, start;
        private boolean dragging, may;
        private android.view.VelocityTracker speed;

        Root() {
            super(MainActivity.this);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent e) {
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                downX = e.getX();
                downY = e.getY();
                dragging = false;
                may = drawerOpen || downX < dp(40);
                return false;
            }
            if (e.getActionMasked() != MotionEvent.ACTION_MOVE || !may) return false;
            float x = e.getX() - downX, y = Math.abs(e.getY() - downY);
            if (Math.abs(y) > slop && y > Math.abs(x)) may = false;
            if (!may || Math.abs(x) < slop || Math.abs(x) < y * 1.5f || (x > 0) == drawerOpen) return false;
            dragging = true;
            downX = e.getX();
            if (!drawerOpen) readyDrawer();
            drawer.animate().cancel();
            scrim.animate().cancel();
            start = drawer.getTranslationX();
            speed = android.view.VelocityTracker.obtain();
            return true;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (!dragging) return super.onTouchEvent(e);
            speed.addMovement(e);
            int wide = drawerWidth();
            float x = Math.max(-wide, Math.min(0, start + e.getX() - downX));
            if (e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                drawer.setTranslationX(x);
                scrim.setAlpha(1 + x / wide);
            } else if (e.getActionMasked() == MotionEvent.ACTION_UP || e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                dragging = false;
                speed.computeCurrentVelocity(1000);
                float v = speed.getXVelocity();
                speed.recycle();
                boolean open = Math.abs(v) > dp(400) ? v > 0 : x > -wide / 2f;
                drawerOpen = true;
                if (open) openDrawer();
                else closeDrawer();
            }
            return true;
        }
    }

    /** How full the context is, as a ring. */
    private static final class Ring extends View {
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private float share;

        Ring(Context c) {
            super(c);
            paint.setStyle(android.graphics.Paint.Style.STROKE);
            paint.setStrokeWidth(Ui.dp(c, 2.4f));
            paint.setStrokeCap(android.graphics.Paint.Cap.ROUND);
        }

        void set(float share) {
            this.share = share;
            invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            float in = paint.getStrokeWidth() / 2 + 1;
            paint.setColor(Ui.blend(Ui.color(getContext(), R.color.muted), Ui.color(getContext(), R.color.surface2), 0.6f));
            canvas.drawOval(in, in, getWidth() - in, getHeight() - in, paint);
            paint.setColor(Ui.color(getContext(), share > 0.85f ? R.color.warn : R.color.accent));
            if (share > 0) canvas.drawArc(in, in, getWidth() - in, getHeight() - in, -90, Math.max(8, 360 * Math.min(1, share)), false, paint);
        }
    }

    /** A round button of the message box: 48 dp to touch, the circle a little smaller. */
    private ImageView round(int icon, String description, int ground, int tint) {
        ImageView v = Ui.iconButton(this, icon, description);
        paintRound(v, ground, tint);
        return v;
    }

    private void paintRound(ImageView v, int ground, int tint) {
        v.setColorFilter(Ui.color(this, tint));
        v.setBackground(new Ui.Inset(Ui.ripple(this, ground == 0 ? null : Ui.round(this, Ui.color(this, ground), 20), 20), dp(4)));
    }

    private void buildUi() {
        root = new Root();
        main = Ui.column(this);
        root.addView(main, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));

        // top bar: the chat's name over the model that answers in it
        LinearLayout bar = Ui.row(this);
        bar.setPadding(dp(4), dp(4), dp(4), dp(4));
        ImageView menu = Ui.iconButton(this, R.drawable.ic_menu, "Chats");
        menu.setOnClickListener(v -> openDrawer());
        bar.addView(menu);
        LinearLayout centre = Ui.column(this);
        centre.setGravity(Gravity.CENTER_VERTICAL);
        centre.setMinimumHeight(dp(48));
        centre.setPadding(dp(10), dp(3), dp(10), dp(3));
        centre.setBackground(Ui.ripple(this, null, 14));
        Ui.tappable(centre);
        title = Ui.text(this, "", 16.5f, R.color.text);
        Ui.medium(title);
        Ui.singleLine(title);
        centre.addView(title, Ui.lp(Ui.WRAP, Ui.WRAP));
        LinearLayout under = Ui.row(this);
        stateDot = new View(this);
        under.addView(stateDot, Ui.margins(Ui.lp(dp(7), dp(7)), 0, 0, dp(6), 0));
        stateLine = Ui.text(this, "", 13, R.color.muted);
        Ui.singleLine(stateLine);
        LinearLayout.LayoutParams stateAt = Ui.lp(Ui.WRAP, Ui.WRAP);
        stateAt.weight = 0.001f; // gives way to the arrow when the name is long
        under.addView(stateLine, stateAt);
        under.addView(Ui.icon(this, R.drawable.ic_expand, R.color.muted), Ui.margins(Ui.lp(dp(16), dp(16)), dp(2), 0, 0, 0));
        centre.addView(under, Ui.lp(Ui.WRAP, Ui.WRAP));
        centre.setOnClickListener(v -> Sheets.model(this));
        bar.addView(centre, Ui.lp(0, Ui.WRAP, 1));
        callButton = Ui.iconButton(this, R.drawable.ic_voice_call, "Start voice mode");
        callButton.setOnClickListener(v -> {
            app.voice.quiet(); // the microphone and the sound are the call's now
            startActivity(new Intent(this, VoiceActivity.class));
        });
        bar.addView(callButton);
        freshButton = Ui.iconButton(this, R.drawable.ic_new, "New chat");
        freshButton.setOnClickListener(v -> newChat());
        bar.addView(freshButton);
        moreButton = Ui.iconButton(this, R.drawable.ic_more, "More for this chat");
        moreButton.setOnClickListener(v -> chatMenu());
        bar.addView(moreButton);
        main.addView(bar, Ui.lp(Ui.MATCH, Ui.WRAP));

        // conversation
        FrameLayout content = new FrameLayout(this);
        scroll = new ChatScroll(this);
        list = Ui.column(this);
        scroll.addView(list, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        content.addView(scroll, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        empty = Ui.column(this);
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.setPadding(dp(30), 0, dp(30), dp(30));
        TextView emptyTitle = Ui.text(this, "What do you want to ask?", 22, R.color.text);
        Ui.medium(emptyTitle);
        emptyTitle.setGravity(Gravity.CENTER);
        empty.addView(emptyTitle);
        emptySub = Ui.text(this, "", 14.5f, R.color.muted);
        emptySub.setGravity(Gravity.CENTER);
        emptySub.setPadding(0, dp(8), 0, 0);
        empty.addView(emptySub);
        emptyStart = Ui.button(this, "", Ui.PLAIN);
        emptyStart.setVisibility(View.GONE);
        emptyStart.setOnClickListener(v -> Sheets.model(this));
        empty.addView(emptyStart, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), 0, dp(16), 0, 0));
        content.addView(empty, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.CENTER));
        jump = Ui.iconButton(this, R.drawable.ic_down, "Go to the newest message");
        jump.setBackground(new Ui.Inset(
                Ui.ripple(this, Ui.round(this, Ui.color(this, R.color.surface), 20, Ui.color(this, R.color.border)), 20), dp(4)));
        jump.setVisibility(View.GONE);
        jump.setOnClickListener(v -> scroll.follow(true));
        scroll.changed = this::paintJump;
        FrameLayout.LayoutParams jumpParams = new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        jumpParams.bottomMargin = dp(4);
        content.addView(jump, jumpParams);
        main.addView(content, Ui.lp(Ui.MATCH, 0, 1));

        // notice (editing, a model being started, a start that failed) and composer
        notice = Ui.column(this);
        notice.setVisibility(View.GONE);
        notice.setBackground(Ui.round(this, Ui.color(this, R.color.surface2), 16));
        notice.setPadding(dp(16), dp(6), dp(8), dp(6));
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        main.addView(notice, Ui.lp(Ui.MATCH, Ui.WRAP));

        composer = Ui.column(this);
        queueBox = Ui.column(this);
        queueBox.setVisibility(View.GONE);
        composer.addView(queueBox, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(6)));
        // the message box: commands, files and the voice's line over the text, everything that acts on it below
        LinearLayout card = Ui.column(this);
        card.setBackground(Ui.round(this, Ui.color(this, R.color.surface), 26, Ui.color(this, R.color.border)));
        card.setClipToOutline(true);
        slash = new SlashMenu(this, content);
        card.addView(slash.view(), Ui.lp(Ui.MATCH, 0));
        fileBox = Ui.column(this);
        fileBox.setVisibility(View.GONE);
        fileBox.setPadding(dp(10), dp(6), dp(10), 0);
        card.addView(fileBox, Ui.lp(Ui.MATCH, Ui.WRAP));
        voiceLine = Ui.text(this, "", 14, R.color.accent);
        voiceLine.setGravity(Gravity.CENTER_VERTICAL);
        voiceLine.setMinHeight(dp(44));
        voiceLine.setPadding(dp(18), dp(4), dp(18), 0);
        voiceLine.setVisibility(View.GONE);
        voiceLine.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        voiceLine.setOnClickListener(v -> app.voice.hush()); // a tap on "Reading aloud" stops it
        card.addView(voiceLine, Ui.lp(Ui.MATCH, Ui.WRAP));
        Box box = new Box(this);
        box.back = () -> {
            if (!slash.shown()) return false;
            slash.dismiss();
            return true;
        };
        input = box;
        input.setBackground(null);
        input.setHint("Message");
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        input.setTextColor(Ui.color(this, R.color.text));
        input.setHintTextColor(Ui.color(this, R.color.muted));
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        Ui.noLearning(input);
        input.setMaxLines(7);
        input.setMinHeight(dp(48));
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setPadding(dp(18), dp(12), dp(18), dp(4));
        input.addTextChangedListener(new TextWatcher() {
            private String was = "";
            private boolean fixing;

            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                if (!fixing) was = s.toString();
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (fixing) return;
                // Enter while the list of commands is up takes the marked one, like the send button
                String now = s.toString();
                int enter = now.indexOf('\n');
                if (slash.shown() && enter >= 0 && was.indexOf('\n') < 0 && (now.substring(0, enter) + now.substring(enter + 1)).equals(was)) {
                    fixing = true;
                    s.delete(enter, enter + 1);
                    fixing = false;
                    if (!takeCommand(was, true)) {
                        fixing = true;
                        s.insert(enter, "\n"); // nothing to take: it is a new line after all
                        fixing = false;
                    }
                }
                renderComposer();
                renderSuggestions();
            }
        });
        input.setOnTouchListener((v, e) -> {
            // a tap on the message box brings back a list that was put away (a click is not always reported here)
            if (e.getActionMasked() == MotionEvent.ACTION_UP && e.getEventTime() - e.getDownTime() < 400 && slash.wanted()) renderSuggestions();
            return false;
        });
        input.setOnKeyListener((v, code, event) -> {
            // a real keyboard: arrows move the mark, Tab takes it, Escape puts the list away
            if (!slash.shown() || event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (code == KeyEvent.KEYCODE_DPAD_DOWN) slash.move(1);
            else if (code == KeyEvent.KEYCODE_DPAD_UP) slash.move(-1);
            else if (code == KeyEvent.KEYCODE_TAB) slash.accept();
            else if (code == KeyEvent.KEYCODE_ESCAPE) slash.dismiss();
            else return false;
            return true;
        });
        card.addView(input, Ui.lp(Ui.MATCH, Ui.WRAP));
        LinearLayout tools = Ui.row(this);
        tools.setPadding(dp(4), 0, dp(4), dp(2));
        attachButton = round(R.drawable.ic_attach, "Attach text files", 0, R.color.muted);
        attachButton.setOnClickListener(v -> pickFiles());
        tools.addView(attachButton);
        LinearLayout chips = Ui.row(this);
        effortView = Ui.chip(this, R.drawable.ic_think, R.color.surface2);
        effortView.setOnClickListener(v -> effortMenu());
        chips.addView(effortView);
        toolsView = Ui.chip(this, R.drawable.ic_tools, R.color.surface2);
        toolsView.setVisibility(View.GONE);
        toolsView.setOnClickListener(v -> {
            if (toPhone()) PhoneSheet.tools(this);
            else Sheets.tools(this, false);
        });
        chips.addView(toolsView, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), dp(6), 0, 0, 0));
        contextView = Ui.row(this);
        contextView.setMinimumHeight(dp(48));
        contextView.setPadding(dp(16), 0, dp(16), 0);
        contextView.setBackground(Ui.inset(Ui.ripple(this, null, 18), dp(6)));
        Ui.tappable(contextView);
        contextRing = new Ring(this);
        contextView.addView(contextRing, Ui.margins(Ui.lp(dp(16), dp(16)), 0, 0, 0, 0));
        contextText = Ui.text(this, "", 13.5f, R.color.muted);
        Ui.singleLine(contextText);
        contextView.addView(contextText, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), dp(6), 0, 0, 0));
        contextView.setOnClickListener(v -> ContextSheet.show(this)); // what fills the window, part by part
        chips.addView(contextView);
        HorizontalScrollView chipScroll = new HorizontalScrollView(this); // large type or a long name: they slide
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipScroll.setHorizontalFadingEdgeEnabled(true);
        chipScroll.setFadingEdgeLength(dp(16));
        chipScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        chipScroll.addView(chips);
        tools.addView(chipScroll, Ui.lp(0, Ui.WRAP, 1));
        // while a reply is being written the main button stops it; this one sends what was typed meanwhile
        queueButton = round(R.drawable.ic_send, "Send when the reply is done. Hold to send now", R.color.surface2, R.color.accent);
        queueButton.setVisibility(View.GONE);
        queueButton.setOnClickListener(v -> send());
        queueButton.setOnLongClickListener(v -> {
            sendText(input.getText().toString(), "steer");
            return true;
        });
        tools.addView(queueButton);
        // the microphone: held while you talk, or tapped; while an answer is read aloud a tap stops the reading
        micButton = round(R.drawable.ic_mic, "", 0, R.color.muted);
        micButton.setTooltipText(null); // holding it is talking
        micButton.setVisibility(View.GONE);
        micButton.setOnTouchListener((v, event) -> {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    app.voice.press();
                    break;
                case MotionEvent.ACTION_UP:
                    app.voice.release();
                    break;
                case MotionEvent.ACTION_CANCEL:
                    app.voice.abort();
                    break;
                default:
                    break;
            }
            return true;
        });
        micButton.setOnClickListener(v -> { // a screen reader's tap: the same as a short touch
            app.voice.press();
            app.voice.release();
        });
        tools.addView(micButton);
        sendButton = round(R.drawable.ic_send, "Send", R.color.accent, R.color.on_accent);
        sendButton.setOnClickListener(v -> {
            if (live != null) stopReply();
            else send();
        });
        tools.addView(sendButton);
        card.addView(tools, Ui.lp(Ui.MATCH, Ui.WRAP));
        composer.addView(card, Ui.lp(Ui.MATCH, Ui.WRAP));
        main.addView(composer, Ui.lp(Ui.MATCH, Ui.WRAP));

        // drawer
        scrim = new View(this);
        scrim.setBackgroundColor(Ui.color(this, R.color.scrim));
        scrim.setAlpha(0);
        scrim.setVisibility(View.GONE);
        scrim.setOnClickListener(v -> closeDrawer());
        root.addView(scrim, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        drawer = Ui.column(this);
        drawer.setBackgroundColor(Ui.color(this, R.color.surface));
        drawer.setElevation(dp(12));
        drawer.setClickable(true);
        drawer.setVisibility(View.GONE);
        root.addView(drawer, new FrameLayout.LayoutParams(drawerWidth(), Ui.MATCH));
        Ui.pane(drawer, "Chats");
        LinearLayout head = Ui.row(this);
        head.setPadding(dp(20), dp(4), dp(4), 0);
        head.addView(Ui.heading(this, "Chats"), Ui.lp(0, Ui.WRAP, 1));
        ImageView close = Ui.iconButton(this, R.drawable.ic_close, "Close");
        close.setOnClickListener(v -> closeDrawer());
        head.addView(close);
        drawer.addView(head, Ui.lp(Ui.MATCH, Ui.WRAP));
        LinearLayout find = Ui.row(this);
        find.setBackground(Ui.round(this, Ui.color(this, R.color.surface2), 24));
        find.setPadding(dp(14), 0, 0, 0);
        find.addView(Ui.icon(this, R.drawable.ic_search, R.color.muted), Ui.lp(dp(20), dp(20)));
        EditText words = Ui.field(this, "Search chats", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        words.setBackground(null);
        words.setSingleLine(true);
        words.setImeOptions(words.getImeOptions() | android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        words.setPadding(dp(10), 0, dp(4), 0);
        find.addView(words, Ui.lp(0, Ui.WRAP, 1));
        ImageView clear = Ui.iconButton(this, R.drawable.ic_close, "Clear search");
        clear.setColorFilter(Ui.color(this, R.color.muted));
        clear.setPadding(dp(14), dp(14), dp(14), dp(14));
        clear.setVisibility(View.GONE);
        clear.setOnClickListener(v -> words.setText(""));
        find.addView(clear);
        words.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence t, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence t, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable t) {
                chatFilter = t.toString().trim().toLowerCase(java.util.Locale.ROOT);
                clear.setVisibility(t.length() == 0 ? View.GONE : View.VISIBLE);
                renderChatRows();
            }
        });
        chatSearch = words;
        drawer.addView(find, Ui.margins(Ui.lp(Ui.MATCH, dp(48)), dp(12), dp(4), dp(12), dp(8)));
        LinearLayout fresh = Rows.action(this, R.drawable.ic_new, "New chat", null, false, () -> {
            closeDrawer();
            newChat();
        });
        fresh.setPadding(dp(12), 0, dp(12), 0);
        fresh.setMinimumHeight(dp(48));
        fresh.setBackground(Ui.ripple(this, null, 14));
        ((ImageView) fresh.getChildAt(0)).setColorFilter(Ui.color(this, R.color.accent));
        TextView freshWords = (TextView) ((LinearLayout) fresh.getChildAt(1)).getChildAt(0);
        freshWords.setTextColor(Ui.color(this, R.color.accent));
        Ui.medium(freshWords);
        drawer.addView(fresh, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), dp(8), 0, dp(8), 0));
        ScrollView rowsScroll = new ScrollView(this);
        chatRows = Ui.column(this);
        chatRows.setPadding(dp(8), 0, dp(8), dp(8));
        rowsScroll.addView(chatRows, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        drawer.addView(rowsScroll, Ui.lp(Ui.MATCH, 0, 1));
        drawer.addView(line(), Ui.lp(Ui.MATCH, Math.max(1, dp(0.7f))));
        LinearLayout settings = Rows.action(this, R.drawable.ic_settings, "Settings", null, false, () -> {
            closeDrawer();
            Sheets.settings(this);
        });
        settings.setPadding(dp(20), 0, dp(20), 0);
        drawer.addView(settings, Ui.lp(Ui.MATCH, Ui.WRAP));

        setContentView(root);
        applyWidth();
        paintDots();
    }

    private View line() {
        View v = new View(this);
        v.setBackgroundColor(Ui.color(this, R.color.border));
        return v;
    }

    private int drawerWidth() {
        return Math.min(dp(320), (int) (getResources().getDisplayMetrics().widthPixels * 0.86f));
    }

    /** On tablets and in landscape the conversation keeps a readable width. */
    private void applyWidth() {
        int width = getResources().getDisplayMetrics().widthPixels;
        int side = Math.max(dp(14), (width - dp(760)) / 2);
        list.setPadding(side, dp(12), side, dp(18));
        int out = side - dp(6);
        composer.setPadding(out, dp(6), out, dp(8));
        ((LinearLayout.LayoutParams) notice.getLayoutParams()).setMargins(out, dp(6), out, 0);
        drawer.getLayoutParams().width = drawerWidth();
        if (!drawerOpen) drawer.setTranslationX(-drawerWidth());
        drawer.requestLayout();
    }

    // ---------------------------------------------------------------------------------------------
    // talking to the server
    void get(String path, Api.Ok ok) {
        call("GET", path, null, ok, null);
    }

    void call(String method, String path, JSONObject body, Api.Ok ok, Api.Err err) {
        app.phone.discard(method, path); // a chat that is deleted takes a reply the phone is writing in it along
        call(app.phone.takes(method, path), method, path, body, ok, err);
    }

    /** {@code onPhone}: answered by the app itself (a chat kept on the phone, a reply its model writes), not by the server. */
    private void call(boolean onPhone, String method, String path, JSONObject body, Api.Ok ok, Api.Err err) {
        Api.Ok done = result -> {
            if (alive()) ok.run(result);
        };
        Api.Err failed = failure -> {
            if (!alive()) return;
            if (err != null) err.run(failure);
            else fail(failure);
        };
        if (onPhone) app.phone.call(method, path, body, done, failed);
        else api.call(method, path, body, done, failed);
    }

    void fail(Api.Failure failure) {
        Ui.toast(this, failure.getMessage());
    }

    void confirm(String title, String text, String yes, boolean danger, Runnable action) {
        Ask.confirm(this, title, text, yes, danger, action);
    }

    void openSetup(String note) {
        Intent setup = new Intent(this, SetupActivity.class);
        if (note != null) setup.putExtra("note", note);
        startActivity(setup);
        finish();
    }

    private void signedOut() {
        if (!alive()) return;
        prefs.setCookie(null);
        if (OfflineGate.usableWithoutSession(!app.phone.models.installed().isEmpty(), prefs.offline())) {
            // the model on the phone and its chats do not need the server: stay, and say how to sign in again
            if (!needSignIn) {
                needSignIn = true;
                serverChats = new JSONArray();
                mergeChats();
            }
            // the request that found this out is not answered: nothing waits for it any more
            sending = false;
            if (live != null && !live.onPhone) {
                stopFollowing();
                app.voice.hush(); // nothing more of this reply will come
                live = null;
            }
            renderAll();
            renderStatus();
            return;
        }
        openSetup("You were signed out. Enter the password again.");
    }

    /** Whether there is a session with the server. Without one, only the model on the phone can answer. */
    boolean signedIn() {
        return !needSignIn;
    }

    /** Whether the server has been heard from: there is a session and it answered the last time it was asked. */
    boolean serverKnown() {
        return !needSignIn && reachable && status != null;
    }

    void signOut() {
        call("POST", "/api/logout", null, ok -> {
            prefs.setCookie(null);
            if (OfflineGate.usableWithoutSession(!app.phone.models.installed().isEmpty(), prefs.offline())) {
                // the model on the phone, its files and its chats stay: stay in the app, signed out
                needSignIn = true;
                serverChats = new JSONArray();
                mergeChats();
                sending = false;
                if (live != null && !live.onPhone) {
                    stopFollowing();
                    app.voice.hush();
                    live = null;
                }
                renderAll();
                renderStatus();
                return;
            }
            openSetup("Signed out.");
        }, null);
    }

    // ---------------------------------------------------------------------------------------------
    // chats
    void refreshChats() {
        mergeChats(); // the chats on the phone are there at once, and without a connection
        if (needSignIn) return;
        api.get("/api/chats", result -> {
            if (!alive()) return;
            JSONArray rows = result.optJSONArray("chats");
            serverChats = rows == null ? new JSONArray() : rows;
            mergeChats();
        }, failure -> {
            // with a model on the phone the list simply shows what is here; without one this is worth saying
            if (alive() && app.phone.models.installed().isEmpty() && app.phone.store.list().isEmpty()) fail(failure);
        });
    }

    /** The server's chats and the ones kept on the phone as one list: pinned ones first, then the latest first. */
    private void mergeChats() {
        List<JSONObject> pinned = new ArrayList<>(), others = new ArrayList<>();
        for (int i = 0; i < serverChats.length(); i++) {
            JSONObject row = serverChats.optJSONObject(i);
            if (row != null) (row.optBoolean("pinned") ? pinned : others).add(row);
        }
        boolean local = false;
        for (JSONObject row : app.phone.store.list()) {
            (row.optBoolean("pinned") ? pinned : others).add(row);
            local = true;
        }
        if (local) java.util.Collections.sort(others, (a, b) -> Double.compare(b.optDouble("updated", 0), a.optDouble("updated", 0)));
        JSONArray all = new JSONArray();
        for (JSONObject row : pinned) all.put(row);
        for (JSONObject row : others) all.put(row);
        chats = all;
        renderChatRows();
    }

    private void renderChatRows() {
        chatRows.removeAllViews();
        boolean finding = !chatFilter.isEmpty();
        // pinned chats first, as they were; the others in groups by the day they were last changed, each group
        // under a header that opens and closes it
        java.util.List<JSONObject> pinnedRows = new ArrayList<>();
        java.util.LinkedHashMap<String, java.util.List<JSONObject>> groups = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> labels = new java.util.HashMap<>();
        long now = System.currentTimeMillis();
        java.util.TimeZone zone = java.util.TimeZone.getDefault();
        String activeGroup = null;
        for (int i = 0; i < chats.length(); i++) {
            JSONObject row = chats.optJSONObject(i);
            if (row == null || finding && !row.optString("title").toLowerCase(java.util.Locale.ROOT).contains(chatFilter)) continue;
            if (row.optBoolean("pinned")) {
                pinnedRows.add(row);
                continue;
            }
            double updated = row.optDouble("updated", 0);
            String key = ChatDates.key(updated, now, zone);
            if (!groups.containsKey(key)) {
                groups.put(key, new ArrayList<>());
                labels.put(key, ChatDates.label(key, updated, now, zone));
            }
            groups.get(key).add(row);
            if (row.optString("id").equals(chatId)) activeGroup = key;
        }
        if (pinnedRows.isEmpty() && groups.isEmpty()) {
            TextView none = Ui.text(this, finding ? "No chat with that name" : "No chats yet", 14.5f, R.color.muted);
            none.setPadding(dp(12), dp(14), dp(12), dp(12));
            chatRows.addView(none);
        }
        if (!pinnedRows.isEmpty()) {
            chatRows.addView(sectionHead("Pinned"));
            for (JSONObject row : pinnedRows) chatRows.addView(chatLine(row), Ui.lp(Ui.MATCH, Ui.WRAP));
        }
        android.content.SharedPreferences folds = getSharedPreferences("app", MODE_PRIVATE);
        for (java.util.Map.Entry<String, java.util.List<JSONObject>> group : groups.entrySet()) {
            String key = group.getKey();
            java.util.List<JSONObject> rows = group.getValue();
            // Today and Yesterday are open, and so is the group of the chat that is open; a choice of the user's stays
            boolean fallback = ChatDates.openByDefault(key) || key.equals(activeGroup);
            boolean open = finding || folds.getBoolean("chatgroup." + key, fallback);
            chatRows.addView(groupHead(key, labels.get(key), rows.size(), open));
            if (open) for (JSONObject row : rows) chatRows.addView(chatLine(row), Ui.lp(Ui.MATCH, Ui.WRAP));
        }
    }

    private TextView sectionHead(String text) {
        TextView head = Rows.title(this, text);
        head.setPadding(dp(12), dp(12), dp(12), dp(6));
        return head;
    }

    /** The header of a group of chats by date: its name, how many chats, and whether it is open. A tap turns it. */
    private View groupHead(String key, String label, int count, boolean open) {
        LinearLayout head = Ui.row(this);
        head.setBackground(Ui.ripple(this, null, 14));
        head.setMinimumHeight(dp(48));
        TextView name = Rows.title(this, label);
        name.setPadding(0, 0, 0, 0);
        head.addView(name, Ui.lp(0, Ui.WRAP, 1));
        if (!open) head.addView(Ui.text(this, String.valueOf(count), 13.5f, R.color.muted), Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), 0, 0, dp(6), 0));
        ImageView arrow = Ui.icon(this, R.drawable.ic_expand, R.color.muted);
        arrow.setRotation(open ? 180 : 0);
        head.addView(arrow, Ui.lp(dp(20), dp(20)));
        head.setPadding(dp(12), dp(8), dp(14), dp(4));
        Ui.tappable(head);
        head.setContentDescription(label + ", " + count + (count == 1 ? " chat, " : " chats, ") + (open ? "open" : "closed"));
        head.setOnClickListener(v -> {
            if (!chatFilter.isEmpty()) return;
            getSharedPreferences("app", MODE_PRIVATE).edit().putBoolean("chatgroup." + key, !open).apply();
            Motion.change(chatRows);
            renderChatRows();
        });
        return head;
    }

    /** One chat in the list: its name, where it is kept when that is the phone, and what can be done with it. */
    private View chatLine(JSONObject row) {
        String id = row.optString("id");
        boolean pinned = row.optBoolean("pinned"), current = id.equals(chatId), writing = row.optBoolean("live");
        String name = row.optString("title").isEmpty() ? "New chat" : row.optString("title");
        LinearLayout line = Ui.row(this);
        line.setPadding(dp(12), 0, 0, 0);
        line.setMinimumHeight(dp(48));
        line.setBackground(Ui.ripple(this, current ? Ui.round(this, Ui.color(this, R.color.surface2), 14) : null, 14));
        if (writing) {
            View dot = new View(this);
            dot.setBackground(Ui.round(this, Ui.color(this, R.color.accent), 4));
            line.addView(dot, Ui.margins(Ui.lp(dp(8), dp(8)), 0, 0, dp(9), 0));
        }
        TextView view = Ui.text(this, name, 15.5f, R.color.text);
        if (current) Ui.medium(view);
        Ui.singleLine(view);
        line.addView(view, Ui.lp(0, Ui.WRAP, 1));
        if (row.optBoolean("local")) line.addView(Ui.icon(this, R.drawable.ic_phone, R.color.muted), Ui.margins(Ui.lp(dp(16), dp(16)), dp(6), 0, 0, 0));
        line.setContentDescription(name + (row.optBoolean("local") ? ", kept on this phone" : "") + (writing ? ", a reply is being written" : "") + (current ? ", open now" : ""));
        Ui.tappable(line);
        line.setOnClickListener(v -> {
            closeDrawer();
            if (!id.equals(chatId)) openChat(id);
        });
        ImageView more = Ui.quietIcon(this, R.drawable.ic_more, "More for " + name);
        View.OnClickListener open = v -> new Menu(this)
                .add(R.drawable.ic_pin, pinned ? "Unpin" : "Pin to the top", false, () -> pinChat(id, !pinned))
                .add(R.drawable.ic_edit, "Rename", false, () -> rename(id, name))
                .add(R.drawable.ic_delete, "Delete", true, () -> deleteChat(id, name)).show(more, true);
        more.setOnClickListener(open);
        line.setOnLongClickListener(v -> {
            open.onClick(v);
            return true;
        });
        line.addView(more);
        return line;
    }

    /** What can be done with the open chat, from the dots in the top bar. */
    private void chatMenu() {
        if (chatId == null || chat == null) return;
        String id = chatId, name = chat.optString("title").isEmpty() ? "New chat" : chat.optString("title");
        boolean pinned = chat.optBoolean("pinned");
        Menu menu = new Menu(this).add(R.drawable.ic_edit, "Rename", false, () -> rename(id, name))
                .add(R.drawable.ic_note, "Instructions", false, () -> Sheets.chat(this))
                .add(R.drawable.ic_pin, pinned ? "Unpin" : "Pin to the top", false, () -> pinChat(id, !pinned));
        if (!messages.isEmpty()) {
            menu.add(R.drawable.ic_copy, "Copy chat", false, () -> Ui.copy(this, chatAsText()));
            menu.add(R.drawable.ic_share, "Share chat", false, () -> {
                Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, name).putExtra(Intent.EXTRA_TEXT, chatAsText());
                startActivity(Intent.createChooser(send, "Share chat"));
            });
        }
        menu.add(R.drawable.ic_delete, "Delete", true, () -> deleteChat(id, name)).show(moreButton, true);
    }

    private void rename(String id, String name) {
        EditText field = Ui.field(this, "Name", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        field.setText(name);
        field.setSelectAllOnFocus(true);
        android.app.Dialog dialog = Ask.show(this, "Rename chat", null, field, "Rename", false, () -> {
            String wanted = field.getText().toString().trim();
            if (wanted.isEmpty()) return "Enter a name.";
            call("PATCH", "/api/chats/" + id, Api.json("title", wanted), result -> {
                if (id.equals(chatId)) chatChanged(result.optJSONObject("chat"));
                else refreshChats();
            }, null);
            return null;
        });
        if (dialog.getWindow() != null) dialog.getWindow().setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        field.requestFocus();
    }

    /** Pinned chats stay at the top of the list, in the order they were pinned. */
    void pinChat(String id, boolean pinned) {
        call("PATCH", "/api/chats/" + id, Api.json("pinned", pinned), result -> {
            if (id.equals(chatId) && result.optJSONObject("chat") != null) chat = result.optJSONObject("chat");
            refreshChats();
        }, null);
    }

    /** Asked for in the list of chats or from the open chat's own menu. */
    private void deleteChat(String id, String name) {
        String shown = name.length() > 60 ? name.substring(0, 60) + "…" : name;
        confirm("Delete this chat?", "“" + shown + "” is deleted permanently.", "Delete", true, () ->
                call("DELETE", "/api/chats/" + id, null, result -> {
                    prefs.setDraft(id, null);
                    if (id.equals(chatId)) newChat();
                    refreshChats();
                }, null));
    }

    void newChat() {
        saveDraft();
        epoch++;
        stopFollowing();
        chatId = null;
        chat = null;
        live = null;
        editing = -1;
        forgetVoice();
        pendingTools = null; // a new chat starts from the default again, never from the last chat's choice
        pendingSkill = null;
        queue = new JSONArray();
        files.clear();
        messages.clear();
        views.clear();
        scroll.follow(false);
        restoreDraft();
        renderAll();
        renderChatRows();
    }

    private void openChat(String id) {
        int token = ++epoch;
        get("/api/chats/" + id, view -> {
            if (token != epoch) return;
            saveDraft();
            editing = -1;
            files.clear();
            pendingSkill = null;
            views.clear();
            scroll.follow(false);
            applyView(view);
            restoreDraft();
            renderChatRows();
            if (Motion.on()) { // another conversation: it fades in instead of being there from one frame to the next
                scroll.setAlpha(0f);
                scroll.animate().alpha(1f).setDuration(Motion.OUT).setInterpolator(Motion.MOVE).start();
            }
        });
    }

    /** Fetch the open chat again: after the app comes back, or when a reply ended while we were away. */
    private void resync() {
        if (chatId == null) return;
        String kept = app.phone.movedTo(chatId);
        if (kept != null) { // its last exchange could not be given to the server: it goes on as a chat on the phone
            openChat(kept);
            return;
        }
        int token = epoch;
        String path = "/api/chats/" + chatId;
        boolean onPhone = app.phone.takes("GET", path);
        if (!onPhone && needSignIn) return; // what is on the screen is all there is until the server is signed in to
        Api.Ok shown = view -> {
            if (alive() && token == epoch) applyView(view);
        };
        Api.Err failed = failure -> {
            if (!alive() || token != epoch) return;
            if (failure.status == 404) {
                Ui.toast(this, failure.getMessage());
                newChat();
            } else if (started) {
                ui.postDelayed(() -> { if (started && token == epoch) resync(); }, 3000);
            }
        };
        if (onPhone) app.phone.call("GET", path, null, shown, failed);
        else api.get(path, shown, failed);
    }

    private void applyView(JSONObject view) {
        stopFollowing();
        chat = view.optJSONObject("chat");
        chatId = chat == null ? null : chat.optString("id");
        JSONObject notes = view.optJSONObject("compact");
        if (notes != null && notes.optBoolean("running") && !compacting && chatId != null) {
            compacting = true; // asked for earlier, perhaps on another device: wait for it here as well
            pollCompact(chatId);
        }
        messages.clear();
        JSONArray rows = view.optJSONArray("messages");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null) messages.add(Msg.from(row));
        }
        queue = view.optJSONArray("queue") == null ? new JSONArray() : view.optJSONArray("queue");
        live = null;
        JSONObject now = view.optJSONObject("live");
        if (now != null) {
            Live l = new Live();
            l.messageId = now.optLong("message_id");
            l.seq = now.optInt("seq");
            l.phase = now.optString("phase");
            l.since = SystemClock.elapsedRealtime();
            l.onPhone = "phone".equals(now.optString("by")); // said by the view: the reply may be over by now
            JSONObject asking = now.optJSONObject("asking");
            if (asking != null && "need".equals(asking.optString("state"))) {
                l.running = asking; // allowed already: the reply only waits for the phone's position
                supply(l, asking);
            } else if (asking != null) {
                l.asking = asking;
                l.askIndex = asking.optInt("i", -1);
            }
            for (Msg m : messages) {
                if (m.id == l.messageId) {
                    l.content.append(m.content);
                    l.reasoning.append(m.reasoning);
                    for (int k = 0; k < m.searches.length(); k++) l.searches.put(m.searches.opt(k));
                }
            }
            if (l.reasoning.length() > 0) {
                // we joined part-way: how long it has been thinking is not known exactly
                l.thinkStart = l.since;
                if (l.content.length() > 0) {
                    l.thinkEnd = l.since;
                    l.thinkTimed = false;
                }
            }
            l.settled = now.optBoolean("final");
            live = l;
            if (chatId != null && chatId.equals(speakChat) && l.messageId > speakAfter && answersSpoken(l.messageId)) speakId = l.messageId;
        }
        if (speakChat != null && !speakChat.equals(chatId)) forgetVoice(); // another chat is open: its replies were not asked aloud
        app.voice.hold(live != null && live.asking != null);
        if (live != null && live.settled) {
            speak(live, false);
        } else if (live == null && speakId >= 0) {
            // The reply ended while nobody followed it. One that ended well is read from the stored text. One
            // that failed is read to its end if it was being read; one that was stopped or cut short is not read on.
            for (Msg m : messages) {
                if (m.id != speakId) continue;
                if ("done".equals(m.status) && !m.stats.optBoolean("steered")) app.voice.say(speakId, m.content, true);
                else app.voice.close(speakId, "error".equals(m.status) ? m.content : null);
            }
        }
        renderAll();
        if (live != null) follow();
    }

    /**
     * Whether the reply {@code id} answers a message that was spoken: the server says so with the message, and a
     * server from before it knew of spoken messages gives back the words that were said.
     */
    private boolean answersSpoken(long id) {
        Msg before = null;
        for (Msg m : messages) {
            if (m.id == id) return before != null && before.isUser() && (before.voice || before.content.trim().equals(speakText));
            before = m;
        }
        return false;
    }

    /** Hands the answer of a reply to the voice, if it is the reply to read aloud. Only called with text that stays. */
    private void speak(Live l, boolean done) {
        if (speakId >= 0 && l.messageId == speakId) app.voice.say(speakId, l.content.toString(), done);
    }

    private void forgetVoice() {
        speakId = speakAfter = -1;
        speakChat = speakText = null;
        app.voice.forget();
    }

    private void follow() {
        final Live mine = live;
        Api.Events events = event -> live != mine || !alive() || onEvent(mine, event);
        mine.cancel = mine.onPhone ? app.phone.follow(chatId, mine.seq, events) : api.follow(chatId, mine.seq, events, this::signedOut);
    }

    private void stopFollowing() {
        if (live != null && live.cancel != null) live.cancel.set(true);
    }

    private boolean onEvent(Live l, JSONObject event) {
        long now = SystemClock.elapsedRealtime();
        l.seq++; // where the watching service picks up when the app leaves the screen
        switch (event.optString("t")) {
            case "c":
                l.content.append(event.optString("d"));
                if (l.reasoning.length() > 0 && l.thinkEnd == 0) l.thinkEnd = now;
                if (l.settled) speak(l, false);
                paintLive();
                queueRender();
                return false;
            case "answer":
                // a line the model wrote before a tool call was a step, not the answer: the answer as it now stands
                l.content.setLength(0);
                l.content.append(event.optString("d"));
                if (l.settled) speak(l, false);
                paintLive();
                queueRender();
                return false;
            case "final":
                // no tool call can follow: what the answer holds now stays, and all that is added is the answer.
                // Until here nothing was read aloud, since a line written before a call is taken back.
                l.settled = true;
                speak(l, false);
                return false;
            case "r": {
                String delta = event.optString("d");
                if (l.thinkStart == 0) l.thinkStart = now;
                l.reasoning.append(delta);
                if (l.view != null) l.view.liveThought(delta);
                paintLive();
                return false;
            }
            case "phase":
                l.phase = event.optString("v");
                paintLive();
                return false;
            case "compact":
                // the model now has notes in place of the older messages: show where they end
                try {
                    if (chat != null) chat.put("compaction", event.optJSONObject("v"));
                } catch (JSONException ignored) {
                    // the next time the chat is loaded says it as well
                }
                l.phase = "waiting";
                renderAll();
                return false;
            case "s": {
                String state = event.optString("state");
                boolean running = "run".equals(state), asking = "ask".equals(state), need = "need".equals(state);
                l.running = running || need ? event : null;
                if (l.askSince > 0 && l.thinkEnd == 0) l.waited += now - l.askSince;
                l.askSince = asking ? now : 0;
                l.asking = asking ? event : null;
                l.askIndex = asking ? event.optInt("i", -1) : -1;
                if (asking) scroll.follow(false); // bring the question into view
                app.voice.hold(asking); // reading aloud waits while a question is on the screen
                if (!running && !asking && !need) l.searches = withCall(l, event);
                else if (Api.str(event, "detail") != null) l.details.put(event.optInt("i", -1), event.optString("detail"));
                if (need) supply(l, event);
                paintLive();
                return false;
            }
            case "p":
                l.phase = "prompt";
                l.done = event.optInt("done");
                l.total = event.optInt("total");
                paintLive();
                return false;
            case "end": {
                for (Msg m : messages) {
                    if (m.id != l.messageId) continue;
                    m.content = l.content.toString();
                    m.reasoning = l.reasoning.toString();
                    m.status = event.optString("status", "done");
                    m.error = Api.str(event, "error");
                    m.searches = l.searches;
                    JSONObject stats = event.optJSONObject("stats");
                    if (stats != null) m.stats = stats;
                }
                app.voice.hold(false);
                // An answer that stays is read to its end, unless you stopped it. One that never said "final" is
                // read only when it ended well and whole: that is a server from before "final", whose answer is read
                // once it is there. A reply that another message cut short ends "done" as well, with text that may
                // be a line written before a tool call: it is not read.
                String ended = event.optString("status", "done");
                JSONObject how = event.optJSONObject("stats");
                boolean cut = how != null && how.optBoolean("steered");
                if (l.settled ? !"stopped".equals(ended) : "done".equals(ended) && !cut) speak(l, true);
                else if (l.messageId == speakId) app.voice.hush();
                live = null;
                renderAll();
                refreshChats();
                pollSoon();
                String kept = Api.str(event, "moved");
                if (kept != null) {
                    // the phone wrote it in a chat of the server's, and the server could not be given it
                    String why = Api.str(event, "moved_why");
                    Ui.toast(this, (why == null ? "The server could not be reached" : "The server did not take the reply (" + why + ")")
                            + ", so this conversation goes on as a chat on this phone.");
                    app.phone.movedTo(chatId); // said here: opening the server's chat later shows the server's chat
                    if (speakChat != null) speakChat = kept; // the answer goes on being read: it is the same conversation
                    openChat(kept);
                    return true;
                }
                // a waiting message was sent and its reply has begun, or the list of waiting ones may have changed;
                // or the phone wrote this reply and the server has it now, under the numbers it gave the messages
                if (event.optBoolean("next") || queue.length() > 0 || event.optBoolean("synced")) resync();
                return true;
            }
            case "idle":
                // the reply ended before we connected: the stored chat has the final text
                live = null;
                resync();
                return true;
            default:
                return false;
        }
    }

    /** The finished calls of a reply with the one this event ends added: what the server will also store. */
    static JSONArray withCall(Live l, JSONObject event) {
        try {
            int index = event.optInt("i", l.searches.length());
            JSONObject call = new JSONObject().put("query", event.optString("q"));
            call.put("results", event.optJSONArray("results") == null ? new JSONArray() : event.optJSONArray("results"));
            call.put("kind", event.optString("kind", "web")).put("label", event.optString("label", "Web search"));
            for (String key : new String[]{"error", "out"}) if (Api.str(event, key) != null) call.put(key, Api.str(event, key));
            if (l.details.get(index) != null) call.put("detail", l.details.get(index));
            // a new list each time: the view draws the calls again when it is given another list
            JSONArray next = new JSONArray();
            for (int i = 0; i < l.searches.length(); i++) next.put(l.searches.opt(i));
            next.put(index, call);
            l.searches = next;
        } catch (JSONException ignored) {
            // a call that cannot be listed is still part of the stored reply
        }
        return l.searches;
    }

    // ---------------------------------------------------------------------------------------------
    // drawing the conversation
    void renderAll() {
        String name = chat == null ? "" : chat.optString("title");
        title.setText(name.isEmpty() ? "New chat" : name);
        freshButton.setVisibility(chatId == null && messages.isEmpty() ? View.GONE : View.VISIBLE);
        moreButton.setVisibility(chat == null ? View.GONE : View.VISIBLE);
        // what is new in the conversation that is already open comes in with a short movement
        boolean same = chatId != null && (chatId.equals(drawnChat) || drawnChat == null && drawnLast == 0);
        long lastBefore = same ? drawnLast : Long.MAX_VALUE;
        drawnChat = chatId;
        drawnLast = 0;
        long lastAssistant = -1;
        for (Msg m : messages) if (!m.isUser()) lastAssistant = m.id;
        Set<Long> keep = new HashSet<>();
        list.removeAllViews();
        JSONObject compaction = chat == null ? null : chat.optJSONObject("compaction");
        long notesUpto = compaction == null ? -1 : compaction.optLong("upto", -1), notesAfter = -1;
        for (Msg m : messages) if (m.id <= notesUpto) notesAfter = m.id;
        for (Msg m : messages) {
            boolean isLive = live != null && m.id == live.messageId;
            String signature = isLive ? "live" : m.signature();
            MessageView view = views.get(m.id);
            // the reply that was being written has ended: its view goes on as the finished one, so nothing jumps
            boolean kept = view != null && !isLive && view.ended(m, signature);
            if (!kept && (view == null || !signature.equals(view.signature))) {
                boolean open = view != null && view.thoughtsOpen();
                view = new MessageView(this, m, this);
                view.signature = signature;
                if (open) view.openThoughts();
                views.put(m.id, view);
            }
            if (isLive) {
                if (live.view != view) {
                    live.view = view;
                    view.showLive(live.content, live.reasoning);
                    view.showSearches(live.searches, live.running, live.asking, live.askIndex, webService);
                }
            } else {
                view.showFinished(m.id == lastAssistant && live == null);
            }
            list.addView(view, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(4)));
            keep.add(m.id);
            if (m.id > lastBefore) Motion.enter(view);
            drawnLast = Math.max(drawnLast, m.id);
            if (m.id == notesAfter) {
                TextView mark = Ui.action(this, "The model reads notes for the part above");
                mark.setGravity(Gravity.CENTER);
                mark.setOnClickListener(v -> ContextSheet.notes(this));
                list.addView(mark, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(14)));
            }
        }
        views.keySet().retainAll(keep);
        empty.setVisibility(messages.isEmpty() ? View.VISIBLE : View.GONE);
        paintJump();
        paintLive();
        renderFiles();
        renderComposer();
        renderNotice();
        renderEffort();
        renderTools();
        renderQueue();
        renderContext();
    }

    private String drawnChat;
    private long drawnLast = Long.MAX_VALUE;

    /** The button that goes to the newest message: there while the reader is somewhere earlier in the conversation. */
    private void paintJump() {
        Motion.show(jump, !scroll.following() && !messages.isEmpty());
    }

    private void paintLive() {
        Live l = live;
        if (l == null || l.view == null) return;
        long now = SystemClock.elapsedRealtime();
        boolean answering = l.content.length() > 0;
        String think = null;
        boolean thinking = false; // the thoughts line is counting: it says that the model is at work
        if (l.reasoning.length() > 0) {
            boolean over = l.thinkEnd > 0 || answering;
            double took = Math.max(0, (l.thinkEnd > 0 ? l.thinkEnd : now) - l.thinkStart - l.waited) / 1000.0;
            thinking = l.thinkTimed && l.asking == null && !over;
            think = !l.thinkTimed || l.asking != null ? "Thoughts" : (over ? "Thought for " : "Thinking… ") + Ui.seconds(took);
        }
        l.view.showSearches(l.searches, l.running, l.asking, l.askIndex, webService);
        // what the reply waits for gets a line of its own only when nothing else shows that it is going on
        String text = "";
        if (l.running != null || l.asking != null) {
            text = ""; // the line for the call says it
        } else if ("compacting".equals(l.phase)) {
            text = "Writing notes on earlier messages…";
        } else if (answering || thinking) {
            text = ""; // the answer is growing, or the thoughts line counts
        } else if (l.searches.length() > 0) {
            text = "Reading the results…";
        } else if (l.onPhone) {
            text = l.reasoning.length() > 0 ? "" : "loading".equals(l.phase) ? "Loading the model…"
                    : "prompt".equals(l.phase) ? "Reading the conversation…" : "Starting…";
        } else if (l.reasoning.length() == 0) {
            if ("waking".equals(l.phase)) {
                text = "Waking the model…";
            } else if ("switching".equals(l.phase)) {
                text = "Switching models…";
            } else if ("prompt".equals(l.phase) && l.total > 0) {
                text = "Reading the conversation…" + (l.total > 2000 ? " " + Math.round(100.0 * l.done / Math.max(1, l.total)) + "%" : "");
            } else if (status != null && !"ready".equals(state())) {
                text = "Waiting for the model…";
            } else if (now - l.since > 4000) {
                text = "Waiting for the model, it may be busy…";
            } else {
                text = "Starting…";
            }
        }
        l.view.liveLabels(think, text);
    }

    private final Runnable renderNow = () -> {
        renderQueued = false;
        if (live == null || live.view == null) return;
        long before = SystemClock.uptimeMillis();
        live.view.liveContent(live.content.toString());
        // long replies cost more to lay out: slow the redraws down rather than fall behind
        renderGap = Math.max(70, Math.min(600, (SystemClock.uptimeMillis() - before) * 5));
    };

    private void queueRender() {
        if (renderQueued) return;
        renderQueued = true;
        ui.postDelayed(renderNow, renderGap);
    }

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (live != null) paintLive();
            if (started) ui.postDelayed(this, 1000);
        }
    };

    // ---------------------------------------------------------------------------------------------
    // composer
    private void renderComposer() {
        boolean writing = live != null;
        sendButton.setImageResource(writing ? R.drawable.ic_stop : R.drawable.ic_send);
        sendButton.setContentDescription(writing ? "Stop the reply" : editing >= 0 ? "Send the edited message" : "Send");
        boolean something = input.getText().toString().trim().length() > 0 || editing < 0 && (!files.isEmpty() || pendingSkill != null);
        boolean usable = writing || !sending && something;
        sendButton.setEnabled(usable);
        if (sendLook != (usable ? writing ? 2 : 1 : 0)) {
            sendLook = usable ? writing ? 2 : 1 : 0;
            paintRound(sendButton, usable ? R.color.accent : R.color.surface2, usable ? R.color.on_accent : R.color.muted);
        }
        // the phone's model takes one message at a time: nothing waits in line behind its reply
        boolean lines = writing && !live.onPhone && !toPhone();
        queueButton.setVisibility(lines && something && editing < 0 ? View.VISIBLE : View.GONE);
        queueButton.setAlpha(sending ? 0.35f : 1f);
        input.setHint(editing >= 0 ? "Edit message" : lines ? "Queue a message" : "Message, or / for commands");
        attachButton.setVisibility(editing >= 0 ? View.GONE : View.VISIBLE);
        fileBox.setVisibility(editing >= 0 || files.isEmpty() && pendingSkill == null ? View.GONE : View.VISIBLE);
        renderVoice();
    }

    /** The microphone and the line above the message box that says what the voice is doing. */
    private void renderVoice() {
        Voice voice = app.voice;
        boolean shown = prefs.voiceButton() && editing < 0 && voice.possible();
        int state = voice.state();
        boolean listening = state == Voice.LISTENING, reading = state == Voice.IDLE && voice.speaking();
        // beside Stop there is room for one more button: what was typed can be sent, else it is the microphone's
        boolean typed = queueButton.getVisibility() == View.VISIBLE && state == Voice.IDLE && !reading;
        micButton.setVisibility(shown && !typed ? View.VISIBLE : View.GONE);
        int look = listening ? 1 : state == Voice.WRITING ? 2 : reading ? 3 : 0;
        if (look != micLook) {
            micLook = look;
            micButton.setImageResource(reading ? R.drawable.ic_stop : R.drawable.ic_mic);
            paintRound(micButton, listening ? R.color.accent : reading ? R.color.surface2 : 0, listening ? R.color.on_accent : reading ? R.color.accent : R.color.muted);
            micButton.setAlpha(state == Voice.WRITING ? 0.45f : 1f);
            micButton.setContentDescription(listening ? "Listening. Let go, or tap, to send" : state == Voice.WRITING ? "Writing down what you said. Tap to cancel"
                    : reading ? "Stop reading aloud" : "Hold to talk, or tap and talk");
        }
        String line = shown ? voice.line() : null;
        voiceLine.setVisibility(line == null ? View.GONE : View.VISIBLE);
        if (line != null && !line.contentEquals(voiceLine.getText())) voiceLine.setText(line);
        voiceLine.setClickable(reading);
    }

    @Override
    public void voiceChanged() {
        if (!ready || !alive()) return;
        renderVoice();
        if (voiceSheet != null) voiceSheet.run();
    }

    /** What you said, as text: sent at once, and its answer is read aloud. */
    @Override
    public boolean heard(String text) {
        if (!ready || !alive()) return false;
        // talking over a reply that is being written means "this instead": that reply ends where it is
        if (editing < 0 && !sending && sendMessage(text, live != null ? "steer" : "queue", true)) return true;
        keepWords(text); // not a moment at which it can be sent: the words are not lost
        return false;
    }

    private void keepWords(String text) {
        int at = Math.max(0, Math.min(input.length(), input.getSelectionStart()));
        String before = input.getText().toString().substring(0, at);
        input.getText().insert(at, (before.isEmpty() || before.endsWith(" ") || before.endsWith("\n") ? "" : " ") + text);
    }

    @Override
    public void voiceNeeds(String what) {
        if (!ready || !alive()) return;
        if ("permission".equals(what)) requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
        else VoiceSheet.show(this);
    }

    /** The lines under which commands and saved prompts are offered while a "/" line is being typed. */
    private void renderSuggestions() {
        String text = input.getText().toString();
        slash.update(editing >= 0 ? new ArrayList<>() : Commands.suggest(this, text), editing >= 0 ? "" : text);
    }

    /** A touch beside the list of commands puts it away; the touch itself goes where it was going. */
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && slash != null && slash.shown()) {
            int[] at = new int[2];
            composer.getLocationOnScreen(at);
            if (e.getRawY() < at[1]) slash.dismiss();
        }
        return super.dispatchTouchEvent(e);
    }

    /** One thing that goes with the next message, or waits to be sent: its words and a cross that takes it back. */
    private LinearLayout waitingRow(int icon, String text, String more, View extra, String drop, Runnable dropped) {
        LinearLayout row = Ui.row(this);
        row.setBackground(Ui.round(this, Ui.color(this, R.color.surface2), 16));
        row.setPadding(dp(14), 0, 0, 0);
        row.addView(Ui.icon(this, icon, R.color.muted), Ui.margins(Ui.lp(dp(18), dp(18)), 0, 0, dp(10), 0));
        TextView name = Ui.text(this, text, 14.5f, R.color.text);
        Ui.singleLine(name);
        row.addView(name, Ui.lp(0, Ui.WRAP, 1));
        if (more != null) row.addView(Ui.text(this, more, 13, R.color.muted), Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), dp(8), 0, 0, 0));
        if (extra != null) row.addView(extra);
        ImageView cross = Ui.quietIcon(this, R.drawable.ic_close, drop);
        cross.setOnClickListener(v -> dropped.run());
        row.addView(cross);
        return row;
    }

    /** The files waiting to go with the next message, each with a rough size and a way to drop it. */
    private void renderFiles() {
        fileBox.removeAllViews();
        if (pendingSkill != null && editing < 0) {
            fileBox.addView(waitingRow(R.drawable.ic_skill, pendingSkill, "Skill", null, "Remove the skill", () -> {
                pendingSkill = null;
                renderFiles();
                renderComposer();
            }), Rows.gap(this, 4));
        }
        for (Attach file : files) {
            fileBox.addView(waitingRow(R.drawable.ic_note, file.name, Ui.shortCount(Math.max(1, file.tokens())) + " tokens", null, "Remove " + file.name, () -> {
                files.remove(file);
                renderFiles();
                renderComposer();
            }), Rows.gap(this, 4));
        }
        long context = status == null ? 0 : status.optLong("n_ctx", 0);
        long need = Attach.tokens(files);
        if (context > 0 && need > context * 0.8) {
            TextView warn = Ui.text(this, "The files may not fit: " + Ui.shortCount(need) + " of " + Ui.shortCount(context) + " tokens", 13, R.color.warn);
            warn.setPadding(dp(8), dp(6), dp(8), dp(2));
            fileBox.addView(warn);
        }
        fileBox.setVisibility(editing >= 0 || files.isEmpty() && pendingSkill == null ? View.GONE : View.VISIBLE);
    }

    /** The messages waiting for the reply in progress, each with a way to send it now or take it back. */
    private void renderQueue() {
        queueBox.removeAllViews();
        queueBox.setVisibility(queue.length() == 0 ? View.GONE : View.VISIBLE);
        if (queue.length() == 0) return;
        TextView head = Rows.title(this, live != null ? "Sent after this reply" : "Not sent yet");
        head.setPadding(dp(14), 0, dp(6), dp(2));
        queueBox.addView(head);
        for (int i = 0; i < queue.length(); i++) {
            JSONObject item = queue.optJSONObject(i);
            if (item == null) continue;
            long id = item.optLong("id");
            JSONArray attached = item.optJSONArray("attachments");
            int count = attached == null ? 0 : attached.length();
            String text = item.optString("content").trim().replace('\n', ' ');
            if (text.isEmpty()) text = count == 1 ? "1 file" : count + " files";
            else if (count > 0) text += "  (+" + (count == 1 ? "1 file" : count + " files") + ")";
            TextView extra;
            if (item.optBoolean("steer") && live != null) {
                extra = Ui.text(this, "Next", 13, R.color.accent);
            } else {
                extra = Ui.small(this, "Send now", Ui.QUIET);
                extra.setOnClickListener(v -> call("POST", "/api/chats/" + chatId + "/queue/" + id + "/now", null, this::applyView, failure -> {
                    fail(failure);
                    resync();
                }));
            }
            queueBox.addView(waitingRow(R.drawable.ic_clock, text, null, extra, "Take the message back", () -> call("DELETE", "/api/chats/" + chatId + "/queue/" + id, null, result -> {
                // back in the box to change it, unless something else is being typed there
                if (input.getText().toString().trim().isEmpty()) setInput(result.optString("content"));
                if (count > 0) Ui.toast(this, "Attach the files again to send them.");
                queue = result.optJSONArray("queue") == null ? new JSONArray() : result.optJSONArray("queue");
                renderQueue();
            }, failure -> {
                fail(failure);
                resync();
            })), Rows.gap(this, 4));
        }
    }

    void setInput(String text) {
        input.setText(text);
        input.setSelection(input.length());
    }

    boolean writing() {
        return live != null;
    }

    private void saveDraft() {
        if (input != null && editing < 0) prefs.setDraft(chatId, input.getText().toString());
    }

    private void restoreDraft() {
        input.setText(prefs.draft(chatId));
        input.setSelection(input.length());
    }

    private void send() {
        String text = input.getText().toString();
        if (editing < 0 && !sending && takeCommand(text, false)) return;
        sendText(text);
    }

    /**
     * The send button or Enter on a "/" line. While the list is up and what was typed is not yet a
     * whole command, the marked row is meant ("/th" takes "/think"); otherwise the line is run as typed.
     */
    private boolean takeCommand(String text, boolean enter) {
        String marked = slash.marked();
        if (marked != null && !marked.equalsIgnoreCase(text.trim())) return slash.accept() || !enter && Commands.run(this, text);
        return Commands.run(this, text);
    }

    void sendText(String text) {
        sendText(text, "queue");
    }

    /**
     * Sends {@code text} as a message, with the waiting files, without looking for a command in it.
     * {@code when}: what happens if a reply is being written: "queue" (sent when it is done) or "steer" (that reply
     * ends where it is and this one is answered now).
     */
    void sendText(String text, String when) {
        sendMessage(text, when, false);
    }

    /** {@code spoken}: said into the microphone. Returns whether the message is on its way. */
    private boolean sendMessage(String text, String when, boolean spoken) {
        boolean withFiles = editing < 0 && (!files.isEmpty() || pendingSkill != null);
        if (text.trim().isEmpty() && !withFiles || sending || live != null && editing >= 0) return false;
        if (live != null && (live.onPhone || toPhone())) {
            Ui.toast(this, "Stop the reply first, or wait until it is done.");
            return false;
        }
        if (!toPhone() && needSignIn) {
            Ui.toast(this, "Sign in to the server, or let this phone answer.");
            return false;
        }
        if (toPhone() && chatId != null && chat == null && !LocalStore.isLocal(chatId)) {
            // a chat of the server's that could not be loaded (no connection since the app was started): nothing
            // of it is here to give the phone's model, so this message starts a chat on the phone
            chatId = null;
            epoch++;
        }
        if (toPhone() && app.phone.models.active() == null) {
            Ui.toast(this, app.phone.available() ? "No model is on this phone yet." : LocalLlama.problem());
            if (app.phone.available()) Sheets.model(this);
            return false;
        }
        if (toPhone() && pendingSkill != null) {
            Ui.toast(this, "Skills work with the desktop model only. Remove the skill, or switch to the desktop.");
            return false;
        }
        if (!toPhone() && LocalStore.isLocal(chatId) && editing >= 0) {
            Ui.toast(this, "This chat is kept on the phone. Switch to the phone's model to edit it.");
            return false;
        }
        sending = true;
        renderComposer();
        askAboutNotifications();
        ensureChat(() -> post(text, when, spoken), () -> {
            sending = false;
            renderComposer();
            if (spoken) keepWords(text);
        });
        return true;
    }

    /** Runs {@code then} once the open chat exists on the server; a new chat is created first. */
    private void ensureChat(Runnable then, Runnable failed) {
        if (chatId != null) {
            then.run();
            return;
        }
        int token = epoch;
        if (toPhone()) {
            // a chat that starts with the phone's model is kept on the phone: no server has to be there
            call(true, "POST", "/api/chats", null, view -> {
                if (token != epoch) {
                    failed.run();
                    return;
                }
                chat = view.optJSONObject("chat");
                chatId = chat == null ? null : chat.optString("id");
                then.run();
            }, failure -> {
                failed.run();
                fail(failure);
            });
            return;
        }
        final JSONObject tools = pendingTools; // chosen before the chat exists on the server; applied right after
        call("POST", "/api/chats", null, view -> {
            if (token != epoch) {
                failed.run();
                return;
            }
            chat = view.optJSONObject("chat");
            chatId = chat == null ? null : chat.optString("id");
            String effort = prefs.effort();
            JSONObject wanted = new JSONObject();
            try {
                if (!effort.isEmpty()) wanted.put("effort", effort);
                if (tools != null) {
                    // the server gave the chat the default tools: say all of the choice, what is off included
                    JSONObject modes = new JSONObject();
                    for (int i = 0; i < sources.length(); i++) {
                        String key = sources.optJSONObject(i) == null ? "" : sources.optJSONObject(i).optString("key");
                        if (!key.isEmpty()) modes.put(key, tools.optString(key, "off"));
                    }
                    wanted.put("tools", modes);
                }
            } catch (JSONException ignored) {
                // neither value can be refused
            }
            if (wanted.length() == 0 || chatId == null) {
                then.run();
            } else {
                call("PATCH", "/api/chats/" + chatId, wanted, result -> {
                    if (result.optJSONObject("chat") != null) chat = result.optJSONObject("chat");
                    then.run();
                }, failure -> then.run());
            }
        }, failure -> {
            failed.run();
            fail(failure);
        });
    }

    private void post(String text, String when, boolean spoken) {
        JSONObject body = Api.json("content", text);
        if (editing >= 0) body = Api.json("content", text, "replace_from", editing);
        else if (!files.isEmpty()) body = Api.json("content", text, "attachments", Attach.json(files));
        try {
            if (editing < 0) {
                body.put("when", when); // only matters when a reply is being written
                if (pendingSkill != null) body.put("skill", pendingSkill);
                // the model is told that it is being listened to, and answers in a few plain sentences
                if (spoken) body.put("voice", true);
            }
        } catch (JSONException ignored) {
            // texts are always accepted
        }
        int token = epoch;
        String id = chatId;
        if (!toPhone() && LocalStore.isLocal(id)) {
            // the desktop model is to go on with a chat that is kept on the phone: the server gets the chat first
            String draft = text;
            app.phone.upload(id, moved -> {
                if (!alive()) return;
                prefs.setDraft(id, null);
                if (token != epoch || !id.equals(chatId)) {
                    sending = false;
                    refreshChats();
                    return;
                }
                chatId = moved;
                try {
                    chat.put("id", moved);
                } catch (JSONException ignored) {
                    // a text is always accepted
                }
                // the chat as the server has it now: its messages have the server's numbers from here on
                call(false, "GET", "/api/chats/" + moved, null, view -> {
                    if (token != epoch) {
                        sending = false;
                        refreshChats();
                        return;
                    }
                    applyView(view);
                    refreshChats();
                    post(draft, when, spoken);
                }, failure -> {
                    sending = false;
                    renderAll();
                    refreshChats();
                    if (spoken) keepWords(draft);
                    fail(failure);
                });
            }, failure -> {
                sending = false;
                if (!alive()) return;
                renderComposer();
                if (spoken) keepWords(draft);
                Ui.toast(this, failure.status == 0 ? "No connection to the server. The phone's model can go on with this chat."
                        : failure.getMessage());
            });
            return;
        }
        boolean onPhone = toPhone();
        if (onPhone) forPhone(body);
        call(onPhone, "POST", "/api/chats/" + id + "/send", body, view -> {
            sending = false;
            if (token != epoch) return;
            if (editing < 0) files.clear();
            editing = -1;
            pendingSkill = null;
            if (!spoken) { // what was being typed while you talked stays in the message box
                input.setText("");
                prefs.setDraft(id, null);
                prefs.setDraft(null, null);
            }
            // A new turn: what was still being read of the last answer is over, and a reply that is being written
            // now is not read either, since this message takes its place or follows it. A message that was
            // spoken is answered aloud, by the reply that begins after everything that is here now; one that
            // was typed is not.
            app.voice.hush();
            speakId = speakAfter = -1;
            speakChat = spoken ? id : null;
            speakText = spoken ? text.trim() : null;
            if (spoken) for (Msg m : messages) speakAfter = Math.max(speakAfter, m.id);
            renderFiles();
            JSONObject now = view.optJSONObject("live");
            if (live != null && now != null && now.optLong("message_id") == live.messageId) {
                // it waits for the reply that is still being written: nothing else on the screen changes
                queue = view.optJSONArray("queue") == null ? new JSONArray() : view.optJSONArray("queue");
                renderQueue();
                renderComposer();
                return;
            }
            scroll.follow(false);
            applyView(view);
            refreshChats();
        }, failure -> {
            sending = false;
            renderComposer();
            if (spoken) keepWords(text);
            fail(failure);
        });
    }

    /** Whether the next message is answered by the model on the phone. */
    boolean toPhone() {
        return app.phone.target();
    }

    /**
     * What the phone's model needs beside the message when the chat is one of the server's: the chat as it is
     * shown here. (A chat kept on the phone is read from the phone's own storage.)
     */
    private void forPhone(JSONObject body) {
        if (LocalStore.isLocal(chatId) || chat == null) return;
        JSONArray history = new JSONArray();
        for (Msg m : messages) history.put(m.json());
        try {
            body.put("chat", chat);
            body.put("history", history);
        } catch (JSONException ignored) {
            // both are JSON already
        }
    }

    /** Chooses which model answers from now on: the one on this phone, or the one on the server. */
    void setTarget(boolean phone) {
        if (phone == app.phone.target()) return;
        if (live != null) {
            Ui.toast(this, "Wait until the reply is done, or stop it.");
            return;
        }
        app.phone.setTarget(phone);
        phoneChanged();
    }

    /** Something about the phone's model changed: its state, its files, or which of the two models answers. */
    void phoneChanged() {
        if (!ready || !alive()) return;
        renderStatus();
        renderEffort();
        renderTools();
        renderComposer();
        if (toolsSheet != null) toolsSheet.run();
    }

    /** Instructions for the open chat ({@code null}: back to the general ones). Creates the chat if it is new. */
    void setInstructions(String text) {
        ensureChat(() -> call("PATCH", "/api/chats/" + chatId, Api.json("system_prompt", text), result -> {
            chatChanged(result.optJSONObject("chat"));
            Ui.toast(this, text == null ? "Instructions removed from this chat" : "Instructions saved for this chat");
        }, null), () -> {});
    }

    void loadPrompts() {
        api.get("/api/me", me -> {
            JSONObject values = me.optJSONObject("settings");
            JSONArray saved = values == null ? null : values.optJSONArray("prompts");
            if (!alive()) return;
            autoCompact = values == null || values.optBoolean("compact", true);
            if (values != null) app.phone.rememberInstructions(values.optString("system_prompt")); // they hold with no connection too
            app.phone.syncMemory(); // and so does your memory: the phone's copy is brought up to date
            JSONObject web = me.optJSONObject("web_search");
            webAvailable = web != null && web.optBoolean("available");
            webService = web == null ? "" : web.optString("service");
            if (values != null && values.optJSONObject("tools_default") != null) toolsDefault = values.optJSONObject("tools_default");
            renderTools();
            loadTools();
            if (saved != null) {
                prompts = saved;
                renderSuggestions();
            }
        }, failure -> {});
    }

    /** Android 13 and later ask before an app may show notifications. Asked once, at the first message. */
    private void askAboutNotifications() {
        if (Build.VERSION.SDK_INT < 33 || !prefs.notifyReplies() || prefs.notifyAsked()) return;
        prefs.setNotifyAsked();
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
        }
    }

    /** From the settings: turning the notice on asks Android for permission when it is still missing. */
    void notificationsWanted() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            prefs.setNotifyAsked();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
        }
    }

    void stopReply() {
        app.voice.hush();
        if (chatId != null) call("POST", "/api/chats/" + chatId + "/stop", null, result -> {}, null);
    }

    @Override
    public void regenerate() {
        if (live != null || sending || chatId == null) return;
        if (!toPhone() && needSignIn) {
            Ui.toast(this, "Sign in to the server, or let this phone answer.");
            return;
        }
        if (toPhone() && chat == null) return;
        if (!toPhone() && LocalStore.isLocal(chatId)) {
            Ui.toast(this, "This chat is kept on the phone. Switch to the phone's model to redo the reply.");
            return;
        }
        sending = true;
        int token = epoch;
        boolean onPhone = toPhone();
        JSONObject again = Api.json("regenerate", true);
        if (onPhone) forPhone(again);
        call(onPhone, "POST", "/api/chats/" + chatId + "/send", again, view -> {
            sending = false;
            if (token != epoch) return;
            // asked for by hand: the reply that is written again is not read aloud
            app.voice.hush();
            speakId = speakAfter = -1;
            speakChat = speakText = null;
            scroll.follow(false);
            applyView(view);
        }, failure -> {
            sending = false;
            fail(failure);
        });
    }

    @Override
    public void edit(Msg message) {
        if (live != null) {
            Ui.toast(this, "Stop the reply first.");
            return;
        }
        if (editing < 0) beforeEdit = input.getText().toString();
        editing = message.id;
        editingFiles = message.fileNames.length;
        input.setText(message.content);
        input.setSelection(input.length());
        input.requestFocus();
        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        renderNotice();
        renderComposer();
    }

    private void cancelEdit() {
        editing = -1;
        setInput(beforeEdit); // what was being typed before comes back
        beforeEdit = "";
        renderNotice();
        renderComposer();
    }

    private void hideKeyboard() {
        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(root.getWindowToken(), 0);
    }

    // ---------------------------------------------------------------------------------------------
    // thinking level and context meter
    static String effortLabel(String value) {
        if (value == null || value.isEmpty()) return "Default";
        for (String[] pair : EFFORTS) if (pair[0].equals(value)) return pair[1];
        return value;
    }

    String currentEffort() {
        if (chat == null) return prefs.effort();
        String value = Api.str(chat, "effort");
        return value == null ? "" : value;
    }

    private void renderEffort() {
        // the phone's model has thinking on or off (its template's switch), not the levels of the server's model
        String value = toPhone() ? app.phone.thinking() ? "" : "none" : currentEffort();
        boolean off = "none".equals(value);
        Ui.paintChip(effortView, off ? "No thinking" : value.isEmpty() ? "Thinking" : effortLabel(value), !off && !value.isEmpty(),
                "Thinking: " + (toPhone() ? off ? "Off" : "On" : effortLabel(value)) + ". Change");
    }

    /** The thinking levels to offer: "" (the model's default), what the model knows, and "none" (off). */
    List<String> effortValues() {
        List<String> values = new ArrayList<>();
        values.add("");
        JSONArray levels = status == null ? null : status.optJSONArray("efforts");
        for (int i = 0; levels != null && i < levels.length(); i++) {
            if (!"none".equals(levels.optString(i))) values.add(levels.optString(i));
        }
        values.add("none");
        return values;
    }

    void setEffort(String value) {
        prefs.setEffort(value);
        if (chatId == null) {
            renderEffort();
        } else {
            call("PATCH", "/api/chats/" + chatId, Api.json("effort", value.isEmpty() ? null : value), result -> {
                if (result.optJSONObject("chat") != null) chat = result.optJSONObject("chat");
                renderEffort();
            }, null);
        }
    }

    // ---------------------------------------------------------------------------------------------
    // tools (web search, running code, skills, tool servers): off in a chat until turned on for that chat
    /** Asks the server which sources of tools it has. The first time this starts its tool servers, so it can take a moment. */
    void loadTools() {
        api.get("/api/tools", result -> {
            if (!alive()) return;
            if (result.optJSONArray("sources") != null) sources = result.optJSONArray("sources");
            if (result.optJSONObject("default") != null) toolsDefault = result.optJSONObject("default");
            locationDetail = result.optString("location_detail", locationDetail);
            renderTools();
            renderSuggestions();
            if (toolsSheet != null) toolsSheet.run();
        }, failure -> {});
    }

    /** The modes of the open chat, or of the chat that the next message will start: {source: "ask" | "allow"}. */
    JSONObject currentTools() {
        if (chat != null) return chat.optJSONObject("tools") == null ? new JSONObject() : chat.optJSONObject("tools");
        return pendingTools != null ? pendingTools : toolsDefault;
    }

    /** "off", "ask" (every call waits for your yes) or "allow". */
    String toolMode(String key) {
        String mode = currentTools().optString(key);
        return "ask".equals(mode) || "allow".equals(mode) ? mode : "off";
    }

    JSONObject source(String key) {
        for (int i = 0; i < sources.length(); i++) {
            JSONObject source = sources.optJSONObject(i);
            if (source != null && key.equals(source.optString("key"))) return source;
        }
        return null;
    }

    void renderTools() {
        if (toPhone()) {
            // the phone's model has its own few tools, chosen on the phone for every chat it answers in
            int on = 0;
            String one = "";
            for (String[] tool : Phone.TOOLS) {
                if ("off".equals(app.phone.toolMode(tool[0]))) continue;
                on++;
                one = tool[1];
            }
            toolsView.setVisibility(View.VISIBLE);
            paintTools(on, one);
            return;
        }
        int on = 0;
        String one = "";
        for (int i = 0; i < sources.length(); i++) {
            JSONObject source = sources.optJSONObject(i);
            if (source == null || "off".equals(toolMode(source.optString("key")))) continue;
            on++;
            one = source.optString("label");
        }
        toolsView.setVisibility(sources.length() > 0 ? View.VISIBLE : View.GONE);
        paintTools(on, one);
    }

    private void paintTools(int on, String one) {
        Ui.paintChip(toolsView, on == 0 ? "Tools" : on == 1 ? "1 tool" : on + " tools", on > 0, "Tools: " + (on == 0 ? "all off" : on == 1 ? one + " on" : on + " on") + ". Change");
    }

    /** Sets one source for the open chat (or the one about to start). {@code done} runs when the server has it. */
    void setTool(String key, String mode, Runnable done) {
        if (chatId == null) {
            try {
                JSONObject next = new JSONObject(currentTools().toString());
                if ("off".equals(mode)) next.remove(key);
                else next.put(key, mode);
                pendingTools = next;
            } catch (JSONException ignored) {
                // a copy of what was valid JSON is valid JSON
            }
            renderTools();
            if (done != null) done.run();
            return;
        }
        call("PATCH", "/api/chats/" + chatId, Api.json("tools", Api.json(key, mode)), result -> {
            if (result.optJSONObject("chat") != null) chat = result.optJSONObject("chat");
            renderTools();
            if (done != null) done.run();
        }, this::fail);
    }

    void setLocationDetail(String detail, Runnable done) {
        call("PATCH", "/api/settings", Api.json("location_detail", detail), result -> {
            locationDetail = detail;
            if (done != null) done.run();
        }, this::fail);
    }

    /** The modes a new chat starts with, kept on the server. */
    void setToolDefault(String key, String mode, Runnable done) {
        call("PATCH", "/api/settings", Api.json("tools_default", Api.json(key, mode)), result -> {
            try {
                if ("off".equals(mode)) toolsDefault.remove(key);
                else toolsDefault.put(key, mode);
            } catch (JSONException ignored) {
                // a text is always accepted
            }
            renderTools();
            if (done != null) done.run();
        }, this::fail);
    }

    // web search by its own name, for the /web command
    /** "off", "ask" (the model asks before each search) or "auto" (it searches without asking). */
    String currentWeb() {
        String mode = webAvailable ? toolMode("web") : "off";
        return "allow".equals(mode) ? "auto" : mode;
    }

    static String webLabel(String mode) {
        return "auto".equals(mode) ? "on" : mode;
    }

    String webServiceName() {
        return webService.isEmpty() ? "the search service" : webService;
    }

    void setWeb(String mode) {
        if (!webAvailable) {
            Ui.toast(this, "Web search is turned off on the server.");
            return;
        }
        String said = "off".equals(mode) ? "Web search is off in this chat"
                : "ask".equals(mode) ? "The model asks you before each web search"
                : "Web search is allowed in this chat";
        setTool("web", "auto".equals(mode) ? "allow" : mode, () -> Ui.toast(this, said));
    }

    /** The names of the user's skills on the server. */
    List<String[]> skills() {
        List<String[]> out = new ArrayList<>();
        JSONObject source = source("skills");
        JSONArray items = source == null ? null : source.optJSONArray("items");
        for (int i = 0; items != null && i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item != null) out.add(new String[]{item.optString("name"), item.optString("description")});
        }
        return out;
    }

    /** The instructions of this skill go along with the next message, whether or not the model may load skills itself. */
    void useSkill(String name) {
        pendingSkill = name;
        renderFiles();
        renderComposer();
    }

    /** The answer to the model's request to make a call. The reply goes on (or the model is told no) once it arrives. */
    @Override
    public void answerSearch(int index, boolean allow, boolean always) {
        Live l = live;
        if (l == null || chatId == null || l.askIndex != index) return;
        JSONObject asked = l.asking;
        boolean position = allow && Where.needed(asked);
        boolean action = allow && PhoneActions.needed(asked); // something the phone's model has done on the phone itself
        l.asking = null; // one answer is enough: take the question away at once
        l.askIndex = -1;
        if (position || action) l.running = asked; // "Finding where you are…" until the phone has said
        paintLive();
        String id = chatId;
        JSONObject body = Api.json("index", index, "allow", allow);
        try {
            if (always) body.put("always", true);
        } catch (JSONException ignored) {
            // a boolean is always accepted
        }
        if (position) Where.fill(this, asked, body, () -> sendAnswer(id, body));
        else if (!action) sendAnswer(id, body);
        else if (!PhoneActions.fill(this, app.phone, id, asked, body, () -> sendAnswer(id, body))) resync(); // it was done or dropped meanwhile
    }

    private void sendAnswer(String id, JSONObject body) {
        call("POST", "/api/chats/" + id + "/tool", body, result -> {
            if (!id.equals(chatId)) return;
            if (result.optJSONObject("chat") != null) chat = result.optJSONObject("chat");
            renderTools();
        }, failure -> {
            supplying = null;
            fail(failure);
            if (id.equals(chatId)) resync();
        });
    }

    /** The call whose position is being found, so that it is sent once: chat, message and number of the call. */
    private String supplying;

    /**
     * A call that needs the phone's position and is allowed already ("Allow" in this chat): the position is
     * sent without a question. Only while the app is on the screen; otherwise it is sent when it is opened.
     * The same for what the phone's model does on the phone with a tool set to "Allow": it is done from here,
     * because another app is opened for it, and the reply itself gives each such call out only once.
     */
    private void supply(Live l, JSONObject asking) {
        String id = chatId;
        int index = asking.optInt("i", -1);
        String key = id + ":" + l.messageId + ":" + index;
        boolean action = PhoneActions.needed(asking);
        if (id == null || !started || key.equals(supplying) || !action && !Where.needed(asking)) return;
        supplying = key;
        JSONObject body = Api.json("index", index, "allow", true);
        if (action) PhoneActions.fill(this, app.phone, id, asking, body, () -> sendAnswer(id, body));
        else Where.fill(this, asking, body, () -> sendAnswer(id, body));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC) {
            boolean given = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            Ui.toast(this, given ? "Hold the microphone and talk"
                    : "Allow the microphone for this app in Android's settings to talk.");
            return;
        }
        if (!Where.permissionAnswered(requestCode)) PhoneActions.permissionAnswered(requestCode);
    }

    void effortMenu() {
        Menu menu = new Menu(this).title("Thinking level");
        if (toPhone()) {
            boolean on = app.phone.thinking();
            menu.pick("Off", "Answers sooner", !on, () -> thinkOnPhone(false)).pick("On", "Thinks before it answers", on, () -> thinkOnPhone(true));
        } else {
            List<String> values = effortValues();
            String current = currentEffort();
            if (!values.contains(current)) values.add(current);
            for (String value : values) menu.pick(value.isEmpty() ? "Default" : effortLabel(value), value.isEmpty() ? "The model's own setting" : null, value.equals(current), () -> setEffort(value));
        }
        menu.show(effortView, false);
    }

    private void thinkOnPhone(boolean on) {
        app.phone.setThinking(on);
        renderEffort();
    }

    private void renderContext() {
        // each model has its own window: the meter is about the one that answers next, from its own last reply
        boolean phone = toPhone();
        JSONObject stats = null;
        for (int i = messages.size() - 1; i >= 0 && stats == null; i--) {
            JSONObject s = messages.get(i).stats;
            if (s.optLong("prompt_tokens", 0) > 0 && "phone".equals(s.optString("by")) == phone) stats = s;
        }
        long total = phone ? app.phone.window : status == null ? 0 : status.optLong("n_ctx", 0);
        if (total == 0 && stats != null) total = stats.optLong("n_ctx", 0);
        contextView.setVisibility(!compacting && (total == 0 || stats == null) ? View.GONE : View.VISIBLE);
        if (compacting) {
            contextRing.setVisibility(View.GONE);
            contextText.setText("Writing notes…");
            contextText.setVisibility(View.VISIBLE);
            contextView.setContentDescription("The model is writing notes on earlier messages");
        } else if (total > 0 && stats != null) {
            long used = stats.optLong("prompt_tokens", 0) + stats.optLong("completion_tokens", 0);
            JSONObject notes = chat == null ? null : chat.optJSONObject("compaction");
            // notes written since that reply: its numbers are from before them
            if (notes != null && notes.optLong("upto") != stats.optLong("notes_upto") && notes.optLong("after") > 0) used = notes.optLong("after");
            long percent = Math.min(100, Math.round(100.0 * used / total));
            contextRing.setVisibility(View.VISIBLE);
            contextRing.set(used / (float) total);
            contextText.setText(percent + "%");
            contextText.setVisibility(percent >= 70 ? View.VISIBLE : View.GONE); // the ring says enough until it gets tight
            contextView.setContentDescription("Context " + percent + " percent full of " + Ui.count(total) + " tokens. Details");
        }
    }

    // ---------------------------------------------------------------------------------------------
    // the model: status, start, stop
    String state() {
        return status == null ? "" : status.optString("state");
    }

    /** The models the server offers to choose from, or null when there is only one. */
    JSONArray models() {
        JSONArray list = status == null ? null : status.optJSONArray("models");
        return list != null && list.length() > 1 ? list : null;
    }

    String modelLabel(String id) {
        JSONArray list = models();
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject m = list.optJSONObject(i);
            if (m != null && m.optString("id").equals(id)) return m.optString("label", id);
        }
        return id;
    }

    /** The running model's name, when there are models to choose from. */
    String activeModel() {
        return models() == null ? null : Api.str(status, "model_label");
    }

    /** What a switch is doing right now, for the line under the notice and the model sheet. */
    static String switchPhase(JSONObject job) {
        switch (job.optString("phase")) {
            case "stopping": return "stopping the current model";
            case "restoring": return "it did not start, going back";
            default: return "loading";
        }
    }

    /** About how far a switch has got: it takes 30 to 60 seconds, so this is an estimate that never reaches the end. */
    static float switchShare(JSONObject job) {
        double age = job.optDouble("age", 0);
        if ("stopping".equals(job.optString("phase"))) return (float) Math.min(0.12, age / 60.0);
        return (float) Math.min(0.95, age / 55.0);
    }

    /** A start or switch that failed in the last few minutes and has not been waved away. */
    JSONObject failedSwitch() {
        JSONObject job = status == null ? null : status.optJSONObject("job");
        if (job == null || job.optBoolean("running") || "stop".equals(job.optString("action"))) return null;
        String error = Api.str(job, "error");
        if (error == null || error.isEmpty() || job.optDouble("age", 0) > 300) return null;
        if (job.optDouble("started", 0) == dismissedSwitch) return null;
        return job;
    }

    private double dismissedSwitch;

    /** The model server is up but has unloaded the model after being idle; the next message loads it again. */
    boolean asleep() {
        return status != null && "ready".equals(state()) && status.optBoolean("sleeping");
    }

    private final Runnable poller = this::pollStatus;

    /** Asks the server about the model now instead of at the next turn. */
    void refreshStatus() {
        pollStatus();
    }

    private void pollStatus() {
        ui.removeCallbacks(poller);
        if (!started || needSignIn) return;
        // whether the model is answering someone is only asked while the model sheet shows it: asking counts as use
        api.get(modelSheet != null ? "/api/status?busy=1" : "/api/status", result -> {
            if (!alive()) return;
            reachable = true;
            setStatus(result);
            scheduleStatus();
        }, failure -> {
            if (!alive()) return;
            if (failure.status == 0) {
                reachable = false;
                renderStatus();
            }
            scheduleStatus();
        });
    }

    private void scheduleStatus() {
        if (!started) return;
        JSONObject job = status == null ? null : status.optJSONObject("job");
        boolean changing = "starting".equals(state()) || "loading".equals(state()) || job != null && job.optBoolean("running");
        ui.removeCallbacks(poller);
        ui.postDelayed(poller, changing ? 1500 : 6000);
    }

    void pollSoon() {
        ui.removeCallbacks(poller);
        ui.postDelayed(poller, 300);
    }

    void setStatus(JSONObject result) {
        status = result;
        renderStatus();
    }

    /**
     * The model's state in a few words. {@code alone}: for the top bar, where the words stand by themselves;
     * otherwise they follow "Model: " in the list of chats.
     */
    private String stateText(boolean alone) {
        if (toPhone()) return phoneText(alone);
        if (needSignIn) return alone ? "Not signed in" : "not signed in";
        if (!reachable) return alone ? "No connection" : "no connection";
        String state = state();
        if ("ready".equals(state)) {
            String mode = Api.str(status, "mode");
            long context = status.optLong("n_ctx", 0);
            String label = activeModel();
            String name = label != null ? (mode != null ? label + " · " + mode : label)
                    : mode != null ? mode : context > 0 ? Ui.shortCount(context) + " context" : null;
            if (name == null) return asleep() ? (alone ? "Model asleep" : "asleep") : alone ? "Model on" : "on";
            return asleep() ? name + " · asleep" : name;
        }
        if ("starting".equals(state)) {
            JSONObject job = status.optJSONObject("job");
            String label = job == null || models() == null ? null : Api.str(job, "label");
            return (alone ? "Starting" : "starting") + (label != null ? " " + label : "") + "…";
        }
        if ("loading".equals(state)) return alone ? "Loading…" : "loading…";
        return status == null ? "…" : alone ? "Model off" : "off";
    }

    /** The phone's model in a few words, for the top bar and the list of chats. */
    private String phoneText(boolean alone) {
        Phone phone = app.phone;
        PhoneModels.Entry model = phone.models.active();
        if (!phone.available() || model == null) return alone ? "Phone: no model" : "phone, no model";
        if (phone.loading != null) return alone ? "Phone: loading…" : "phone, loading…";
        return (alone ? "Phone · " : "phone, ") + model.name;
    }

    /** Says to the phone's model what the server can do for it right now: its two tools that need the server. */
    private void tellPhone() {
        Phone phone = app.phone;
        phone.serverReachable = serverKnown();
        phone.desktopReady = phone.serverReachable && "ready".equals(state());
        String name = activeModel();
        phone.desktopName = name == null ? "" : name;
        phone.webAvailable = webAvailable;
        phone.webService = webService;
        phone.locationExact = "exact".equals(locationDetail);
    }

    private void paintDots() {
        String state = state();
        int color = !reachable || status == null || "down".equals(state) || asleep() ? R.color.muted : "ready".equals(state) ? R.color.ok : R.color.warn;
        if (toPhone()) color = app.phone.loading != null ? R.color.warn : app.phone.loaded() ? R.color.ok : R.color.muted;
        else if (needSignIn) color = R.color.muted;
        stateDot.setBackground(Ui.round(this, Ui.color(this, color), 4));
    }

    private void renderStatus() {
        tellPhone();
        paintDots();
        stateLine.setText(stateText(true));
        callButton.setVisibility(needSignIn ? View.GONE : View.VISIBLE); // voice mode is a call to the server
        ((View) title.getParent()).setContentDescription(title.getText() + ". Model: " + stateText(false) + ". Change the model");
        String state = state(), why = "";
        // said only when something stands in the way; what runs is in the top bar
        if (toPhone()) why = !app.phone.available() ? LocalLlama.problem() : app.phone.models.active() == null ? "No model on this phone yet" : "";
        else if (needSignIn) why = "Not signed in to the server";
        else if (!reachable) why = "No connection to the server";
        else if ("down".equals(state)) why = "The model is off";
        else if (status != null && !"ready".equals(state)) why = "The model is getting ready…";
        emptySub.setText(why);
        emptySub.setVisibility(why.isEmpty() ? View.GONE : View.VISIBLE);
        // the one place a model is started from is its sheet: here, and behind the state in the top bar
        boolean startable = reachable && "down".equals(state) && status.optBoolean("control");
        emptyStart.setText(models() != null ? "Start a model" : "Start the model");
        if (toPhone()) {
            startable = app.phone.available() && app.phone.models.active() == null;
            emptyStart.setText("Get a model");
        } else if (needSignIn) {
            startable = false;
        }
        emptyStart.setVisibility(startable ? View.VISIBLE : View.GONE);
        renderNotice();
        renderContext();
        paintLive();
        if (modelSheet != null) modelSheet.run();
    }

    private void renderNotice() {
        String text = null;
        LinearLayout buttons = Ui.row(this);
        String state = state();
        JSONObject job = status == null ? null : status.optJSONObject("job");
        // a model that is simply off has no notice: the top bar says so, and its sheet is where one is started
        if (editing >= 0) {
            text = "Editing replaces this message and everything after it"
                    + (editingFiles > 0 ? (editingFiles == 1 ? ". Its file stays" : ". Its " + editingFiles + " files stay") : "");
            buttons.addView(noticeButton("Cancel edit", this::cancelEdit));
        } else if (needSignIn && !toPhone()) {
            text = "Not signed in to the server";
            buttons.addView(noticeButton("Sign in", () -> openSetup(null)));
            buttons.addView(noticeButton("Use this phone", () -> setTarget(true)));
        } else if (toPhone()) {
            text = null; // the server's model is not the one that answers: what it is doing is in its sheet
        } else if ("starting".equals(state) && job != null) {
            String label = models() == null ? null : Api.str(job, "label");
            text = label != null
                    ? ("switch".equals(job.optString("action")) ? "Switching to " : "Starting ") + label + " · " + switchPhase(job) + " · " + Ui.seconds(job.optDouble("age", 0))
                    : "Starting the model · " + Ui.seconds(job.optDouble("age", 0));
        } else if (("ready".equals(state) || "down".equals(state)) && failedSwitch() != null) {
            JSONObject failed = failedSwitch();
            String back = Api.str(failed, "fell_back");
            text = failed.optString("error") + "." + (back != null ? " " + modelLabel(back) + " is running again." : "");
            buttons.addView(noticeButton("See details", () -> Sheets.model(this)));
            buttons.addView(noticeButton("Dismiss", () -> {
                dismissedSwitch = failed.optDouble("started", 0);
                renderNotice();
            }));
        }
        if (java.util.Objects.equals(text, noticeShown)) return; // drawn already: a tap on its buttons is not lost
        if (noticeShown == null || text == null) Motion.change(main);
        noticeShown = text;
        notice.removeAllViews();
        notice.setVisibility(text == null ? View.GONE : View.VISIBLE);
        if (text == null) return;
        TextView said = Ui.text(this, text, 14.5f, R.color.text);
        said.setPadding(0, dp(7), dp(8), dp(7));
        notice.addView(said);
        if ("starting".equals(state) && job != null) {
            notice.addView(Ui.bar(this, switchShare(job)), Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, dp(8), dp(8)));
        }
        if (buttons.getChildCount() > 0) notice.addView(buttons, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), -dp(14), -dp(6), 0, 0));
    }

    private TextView noticeButton(String label, Runnable action) {
        TextView button = Ui.small(this, label, Ui.QUIET);
        button.setOnClickListener(v -> action.run());
        return button;
    }

    void startModel(String mode) {
        boolean running = "ready".equals(state());
        Runnable go = () -> call("POST", "/api/model/start", Api.json("mode", mode, "replace", running), result -> {
            setStatus(result);
            pollSoon();
        }, null);
        if (running) {
            confirm("Switch to " + mode + " mode?", "The model restarts. Any reply it is writing stops, here and at the desk.", "Switch", false, go);
        } else {
            go.run();
        }
    }

    /**
     * Starts a model, in one of its modes or ({@code mode} null) in the mode it starts in by itself. The running
     * one is stopped first; the server goes back to it if the new one fails.
     */
    void switchModel(String id, String mode) {
        boolean running = "ready".equals(state()) || "loading".equals(state());
        String what = modelLabel(id) + (mode != null ? " in " + mode + " mode" : "");
        JSONObject body = mode != null ? Api.json("model", id, "mode", mode) : Api.json("model", id);
        Runnable go = () -> call("POST", "/api/model/switch", body, result -> {
            setStatus(result);
            pollSoon();
        }, null);
        if (running) {
            confirm("Switch to " + what + "?", "The current model stops, with any reply it is writing here or at the desk. Loading takes up to a minute.", "Switch", false, go);
        } else {
            go.run();
        }
    }

    void stopModel() {
        confirm("Stop the model?", "Any reply it is writing stops, here and at the desk.", "Stop", true,
                () -> call("POST", "/api/model/stop", null, result -> {
                    setStatus(result);
                    pollSoon();
                }, null));
    }

    // ---------------------------------------------------------------------------------------------
    // drawer
    /** Makes the drawer visible where it is, for a movement that follows. */
    private void readyDrawer() {
        hideKeyboard();
        refreshChats();
        drawer.setVisibility(View.VISIBLE);
        scrim.setVisibility(View.VISIBLE);
    }

    private void openDrawer() {
        if (drawer.getVisibility() != View.VISIBLE) readyDrawer();
        drawerOpen = true;
        main.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS); // behind the drawer
        drawer.animate().translationX(0).setDuration(Motion.IN).setInterpolator(Motion.ARRIVE).withEndAction(null).start();
        scrim.animate().alpha(1).setDuration(Motion.IN).setInterpolator(Motion.MOVE).withEndAction(null).start();
    }

    private void closeDrawer() {
        if (!drawerOpen) return;
        drawerOpen = false;
        hideKeyboard();
        main.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        drawer.animate().translationX(-drawerWidth()).setDuration(Motion.OUT).setInterpolator(Motion.LEAVE).withEndAction(() -> {
            if (drawerOpen) return;
            drawer.setVisibility(View.GONE);
            if (chatSearch.length() > 0) chatSearch.setText("");
        }).start();
        scrim.animate().alpha(0).setDuration(Motion.OUT).setInterpolator(Motion.MOVE).withEndAction(() -> {
            if (!drawerOpen) scrim.setVisibility(View.GONE);
        }).start();
    }

    // ---------------------------------------------------------------------------------------------
    String chatAsText() {
        StringBuilder out = new StringBuilder();
        String name = chat == null ? "" : chat.optString("title");
        if (!name.isEmpty()) out.append("# ").append(name).append("\n\n");
        for (Msg m : messages) {
            if (m.content.isEmpty()) continue;
            out.append(m.isUser() ? "You:\n" : "Assistant:\n").append(m.content.trim()).append("\n\n");
        }
        return out.toString().trim() + "\n";
    }

    // ---------------------------------------------------------------------------------------------
    // notes in place of the older messages (compaction)
    boolean compacting, autoCompact = true;

    /** Has the model write notes on the older part of the chat now. {@code focus}: what they should attend to. */
    void compact(String focus) {
        if (chatId == null || messages.size() < 3) {
            Ui.toast(this, "The chat is still too short for notes.");
            return;
        }
        if (live != null || sending || compacting) {
            Ui.toast(this, "Wait until the reply is done.");
            return;
        }
        JSONObject body = new JSONObject();
        try {
            if (focus != null && !focus.trim().isEmpty()) body.put("focus", focus.trim());
        } catch (JSONException ignored) {
            // a string is always accepted
        }
        String id = chatId;
        call("POST", "/api/chats/" + id + "/compact", body, view -> {
            compacting = true;
            renderContext();
            pollCompact(id);
        }, null);
    }

    private void pollCompact(String id) {
        ui.postDelayed(() -> {
            if (!alive() || !id.equals(chatId)) {
                compacting = false;
                return;
            }
            call("GET", "/api/chats/" + id, null, view -> {
                JSONObject state = view.optJSONObject("compact");
                if (!id.equals(chatId)) {
                    compacting = false;
                } else if (state != null && state.optBoolean("running")) {
                    pollCompact(id);
                } else {
                    compacting = false;
                    String error = state == null ? null : Api.str(state, "error");
                    JSONObject now = view.optJSONObject("chat");
                    JSONObject notes = now == null ? null : now.optJSONObject("compaction");
                    if (live == null && !sending) applyView(view);
                    else renderContext();
                    if (error != null) Ui.toast(this, error);
                    else if (notes != null) Ui.toast(this, "Notes written: " + Ui.shortCount(notes.optLong("before")) + " → "
                            + Ui.shortCount(notes.optLong("after")) + " tokens");
                }
            }, failure -> {
                compacting = false;
                renderContext();
            });
        }, 1200);
    }

    /** The model is given the messages themselves again, as far as they fit. */
    void dropNotes() {
        if (chatId == null) return;
        call("DELETE", "/api/chats/" + chatId + "/compact", null, this::applyView, null);
    }

    void chatChanged(JSONObject updated) {
        if (updated != null) chat = updated;
        renderAll();
        refreshChats();
    }
}
