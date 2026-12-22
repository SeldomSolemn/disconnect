package local.qwenchat;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Typeface;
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
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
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
        private int downY;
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
            if (!following) return;
            if (touching || coasting) {
                behind = true;
                return;
            }
            behind = false;
            int end = end();
            if (getScrollY() != end) scrollTo(0, end);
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
            if (following) settle();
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
    private TextView toolsView;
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
    private int micLook = -1;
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
    private View scrim, chipDot, footDot;
    private ChatScroll scroll;
    private TextView title, chipText, emptySub, emptyStart, effortView, contextView, footModel;
    private EditText input;
    private ImageView sendButton, attachButton, jump;
    private final Map<Long, MessageView> views = new HashMap<>();
    private boolean drawerOpen, renderQueued;
    private long renderGap = 70;

    // ---------------------------------------------------------------------------------------------
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        app = (App) getApplication();
        api = app.api;
        prefs = app.prefs;
        files = app.files;
        if (prefs.server().isEmpty() || prefs.cookie() == null) {
            // without a session there is still the model on the phone, once one is there
            if (app.phone.models.installed().isEmpty()) {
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
        restoreDraft();
        renderAll();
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
        if (live != null && live.asking == null && chatId != null && !isFinishing() && !app.phone.writing(chatId)) {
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
    private void buildUi() {
        root = new FrameLayout(this);
        LinearLayout main = Ui.column(this);
        root.addView(main, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));

        // top bar
        LinearLayout bar = Ui.row(this);
        bar.setPadding(dp(2), dp(3), dp(10), dp(3));
        ImageView menu = Ui.iconButton(this, R.drawable.ic_menu, "Chats");
        menu.setOnClickListener(v -> openDrawer());
        bar.addView(menu);
        title = Ui.text(this, "", 16.5f, R.color.text);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        Ui.singleLine(title);
        title.setPadding(dp(6), dp(10), dp(8), dp(10));
        title.setOnClickListener(v -> { if (chat != null) Sheets.chat(this); });
        bar.addView(title, Ui.lp(0, Ui.WRAP, 1));
        LinearLayout chip = Ui.row(this);
        chip.setPadding(dp(11), dp(7), dp(12), dp(7));
        chip.setBackground(Ui.ripple(this, Ui.round(this, Ui.color(this, R.color.surface2), 16, Ui.color(this, R.color.border)), 16));
        chipDot = new View(this);
        chip.addView(chipDot, Ui.margins(Ui.lp(dp(8), dp(8)), 0, 0, dp(7), 0));
        chipText = Ui.text(this, "…", 13.5f, R.color.text);
        Ui.singleLine(chipText);
        chipText.setMaxWidth(dp(190)); // a long model name leaves the chat's title its room
        chip.addView(chipText);
        chip.setOnClickListener(v -> Sheets.model(this));
        bar.addView(chip);
        main.addView(bar, Ui.lp(Ui.MATCH, Ui.WRAP));
        main.addView(line(), Ui.lp(Ui.MATCH, Math.max(1, dp(1))));

        // conversation
        FrameLayout content = new FrameLayout(this);
        scroll = new ChatScroll(this);
        list = Ui.column(this);
        scroll.addView(list, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        content.addView(scroll, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        empty = Ui.column(this);
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.setPadding(dp(30), 0, dp(30), dp(30));
        TextView emptyTitle = Ui.text(this, "What do you want to ask?", 21, R.color.text);
        emptyTitle.setTypeface(Typeface.DEFAULT_BOLD);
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
        jump = new ImageView(this);
        jump.setImageResource(R.drawable.ic_down);
        jump.setColorFilter(Ui.color(this, R.color.text));
        jump.setPadding(dp(9), dp(9), dp(9), dp(9));
        jump.setBackground(Ui.ripple(this, Ui.round(this, Ui.color(this, R.color.surface), 20, Ui.color(this, R.color.border)), 20));
        jump.setElevation(dp(3));
        jump.setContentDescription("Go to the newest message");
        jump.setVisibility(View.GONE);
        jump.setOnClickListener(v -> scroll.follow(true));
        scroll.changed = this::paintJump;
        FrameLayout.LayoutParams jumpParams = new FrameLayout.LayoutParams(dp(40), dp(40), Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        jumpParams.bottomMargin = dp(10);
        content.addView(jump, jumpParams);
        // the conversation and the notice under it share a frame, so the list of commands can float over both
        FrameLayout upper = new FrameLayout(this);
        LinearLayout upperColumn = Ui.column(this);
        upper.addView(upperColumn, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));
        upperColumn.addView(content, Ui.lp(Ui.MATCH, 0, 1));
        main.addView(upper, Ui.lp(Ui.MATCH, 0, 1));

        // notice (editing, a model being started, a start that failed) and composer
        notice = Ui.column(this);
        notice.setVisibility(View.GONE);
        notice.setBackground(Ui.round(this, Ui.color(this, R.color.surface2), 14, Ui.color(this, R.color.border)));
        notice.setPadding(dp(14), dp(10), dp(14), dp(10));
        upperColumn.addView(notice, Ui.lp(Ui.MATCH, Ui.WRAP));
        slash = new SlashMenu(this, upper);

        composer = Ui.column(this);
        queueBox = Ui.column(this);
        queueBox.setVisibility(View.GONE);
        composer.addView(queueBox, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(6)));
        fileBox = Ui.column(this);
        fileBox.setVisibility(View.GONE);
        composer.addView(fileBox, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(6)));
        voiceLine = Ui.text(this, "", 13, R.color.muted);
        voiceLine.setPadding(dp(12), dp(4), dp(12), dp(4));
        voiceLine.setVisibility(View.GONE);
        voiceLine.setOnClickListener(v -> app.voice.hush()); // a tap on "Reading the answer aloud" stops it
        composer.addView(voiceLine, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(4)));
        LinearLayout inputRow = Ui.row(this);
        inputRow.setGravity(Gravity.BOTTOM);
        inputRow.setBackground(Ui.round(this, Ui.color(this, R.color.surface), 24, Ui.color(this, R.color.border)));
        inputRow.setPadding(dp(4), dp(2), dp(4), dp(2));
        attachButton = new ImageView(this);
        attachButton.setImageResource(R.drawable.ic_attach);
        attachButton.setColorFilter(Ui.color(this, R.color.muted));
        attachButton.setPadding(dp(9), dp(9), dp(9), dp(9));
        attachButton.setBackground(Ui.ripple(this, null, 20));
        attachButton.setContentDescription("Attach text files");
        attachButton.setOnClickListener(v -> pickFiles());
        inputRow.addView(attachButton, Ui.margins(Ui.lp(dp(40), dp(40)), 0, 0, dp(2), dp(2)));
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
        input.setMinHeight(dp(44));
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setPadding(0, dp(10), dp(6), dp(10));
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
        inputRow.addView(input, Ui.lp(0, Ui.WRAP, 1));
        // while a reply is being written the main button stops it; this one sends what was typed meanwhile
        queueButton = new ImageView(this);
        queueButton.setImageResource(R.drawable.ic_send);
        queueButton.setPadding(dp(9), dp(9), dp(9), dp(9));
        queueButton.setColorFilter(Ui.color(this, R.color.accent));
        queueButton.setBackground(Ui.ripple(this, Ui.round(this, Ui.color(this, R.color.surface2), 20, Ui.color(this, R.color.border)), 20));
        queueButton.setContentDescription("Send when the reply is done. Hold to send now.");
        queueButton.setVisibility(View.GONE);
        queueButton.setOnClickListener(v -> send());
        queueButton.setOnLongClickListener(v -> {
            sendText(input.getText().toString(), "steer");
            return true;
        });
        inputRow.addView(queueButton, Ui.margins(Ui.lp(dp(40), dp(40)), 0, 0, dp(6), dp(2)));
        // the microphone: held while you talk, or tapped; while an answer is read aloud a tap stops the reading
        micButton = new ImageView(this);
        micButton.setPadding(dp(9), dp(9), dp(9), dp(9));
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
        inputRow.addView(micButton, Ui.margins(Ui.lp(dp(40), dp(40)), 0, 0, dp(2), dp(2)));
        sendButton = new ImageView(this);
        sendButton.setPadding(dp(9), dp(9), dp(9), dp(9));
        sendButton.setColorFilter(Ui.color(this, R.color.on_accent));
        sendButton.setBackground(Ui.ripple(this, Ui.round(this, Ui.color(this, R.color.accent), 20), 20));
        sendButton.setOnClickListener(v -> {
            if (live != null) stopReply();
            else send();
        });
        inputRow.addView(sendButton, Ui.margins(Ui.lp(dp(40), dp(40)), 0, 0, 0, dp(2)));
        composer.addView(inputRow, Ui.lp(Ui.MATCH, Ui.WRAP));
        LinearLayout meta = Ui.row(this);
        effortView = Ui.action(this, "");
        effortView.setOnClickListener(v -> effortMenu());
        meta.addView(effortView);
        toolsView = Ui.action(this, "");
        toolsView.setVisibility(View.GONE);
        toolsView.setOnClickListener(v -> {
            if (toPhone()) PhoneSheet.tools(this);
            else Sheets.tools(this, false);
        });
        meta.addView(toolsView);
        contextView = Ui.text(this, "", 12.5f, R.color.muted);
        contextView.setGravity(Gravity.END);
        contextView.setPadding(dp(8), dp(6), dp(8), dp(6));
        contextView.setOnClickListener(v -> ContextSheet.show(this)); // what fills the window, part by part
        meta.addView(contextView, Ui.lp(0, Ui.WRAP, 1));
        composer.addView(meta, Ui.lp(Ui.MATCH, Ui.WRAP));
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
        LinearLayout head = Ui.row(this);
        head.setPadding(dp(18), dp(8), dp(6), dp(4));
        head.addView(Ui.heading(this, "Chats"), Ui.lp(0, Ui.WRAP, 1));
        ImageView close = Ui.iconButton(this, R.drawable.ic_close, "Close");
        close.setOnClickListener(v -> closeDrawer());
        head.addView(close);
        drawer.addView(head, Ui.lp(Ui.MATCH, Ui.WRAP));
        TextView fresh = Ui.button(this, "New chat", Ui.PRIMARY);
        fresh.setOnClickListener(v -> {
            closeDrawer();
            newChat();
        });
        drawer.addView(fresh, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), dp(14), dp(4), dp(14), dp(10)));
        ScrollView rowsScroll = new ScrollView(this);
        chatRows = Ui.column(this);
        chatRows.setPadding(dp(8), 0, dp(8), dp(8));
        rowsScroll.addView(chatRows, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        drawer.addView(rowsScroll, Ui.lp(Ui.MATCH, 0, 1));
        drawer.addView(line(), Ui.lp(Ui.MATCH, Math.max(1, dp(1))));
        LinearLayout footModelRow = Ui.row(this);
        footModelRow.setPadding(dp(18), dp(14), dp(18), dp(14));
        footModelRow.setBackground(Ui.ripple(this, null, 0));
        footDot = new View(this);
        footModelRow.addView(footDot, Ui.margins(Ui.lp(dp(8), dp(8)), 0, 0, dp(10), 0));
        footModel = Ui.text(this, "Model", 15, R.color.text);
        footModelRow.addView(footModel);
        footModelRow.setOnClickListener(v -> {
            closeDrawer();
            Sheets.model(this);
        });
        drawer.addView(footModelRow, Ui.lp(Ui.MATCH, Ui.WRAP));
        TextView settings = Ui.text(this, "Settings", 15, R.color.text);
        settings.setPadding(dp(18), dp(14), dp(18), dp(16));
        settings.setBackground(Ui.ripple(this, null, 0));
        settings.setOnClickListener(v -> {
            closeDrawer();
            Sheets.settings(this);
        });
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
        composer.setPadding(side - dp(4), dp(8), side - dp(4), dp(4));
        slash.setSides(side - dp(4), side - dp(4));
        ((LinearLayout.LayoutParams) notice.getLayoutParams()).setMargins(side - dp(4), dp(6), side - dp(4), 0);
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

    void confirm(String text, String yes, Runnable action) {
        new AlertDialog.Builder(this)
                .setMessage(text)
                .setNegativeButton("Cancel", null)
                .setPositiveButton(yes, (dialog, which) -> action.run())
                .show();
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
        if (!app.phone.models.installed().isEmpty()) {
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
        if (chats.length() == 0) {
            TextView none = Ui.text(this, "No chats yet.", 14.5f, R.color.muted);
            none.setPadding(dp(10), dp(12), dp(10), dp(12));
            chatRows.addView(none);
        }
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
            if (row == null) continue;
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
        if (!pinnedRows.isEmpty()) {
            chatRows.addView(sectionHead("Pinned", true));
            for (JSONObject row : pinnedRows) chatRows.addView(chatLine(row), Ui.lp(Ui.MATCH, Ui.WRAP));
        }
        android.content.SharedPreferences folds = getSharedPreferences("app", MODE_PRIVATE);
        for (java.util.Map.Entry<String, java.util.List<JSONObject>> group : groups.entrySet()) {
            String key = group.getKey();
            java.util.List<JSONObject> rows = group.getValue();
            // Today and Yesterday are open, and so is the group of the chat that is open; a choice of the user's stays
            boolean fallback = ChatDates.openByDefault(key) || key.equals(activeGroup);
            boolean open = folds.getBoolean("chatgroup." + key, fallback);
            chatRows.addView(groupHead(key, labels.get(key), rows.size(), open));
            if (open) for (JSONObject row : rows) chatRows.addView(chatLine(row), Ui.lp(Ui.MATCH, Ui.WRAP));
        }
    }

    private TextView sectionHead(String text, boolean first) {
        TextView head = Ui.text(this, text, 12.5f, R.color.muted);
        head.setPadding(dp(12), dp(first ? 2 : 12), dp(12), dp(4));
        return head;
    }

    /** The header of a group of chats by date: its name, how many chats, and whether it is open. A tap turns it. */
    private View groupHead(String key, String label, int count, boolean open) {
        LinearLayout head = Ui.row(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setBackground(Ui.ripple(this, null, 10));
        head.setClickable(true);
        head.setMinimumHeight(dp(44));
        TextView name = Ui.text(this, label, 12.5f, R.color.muted);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        head.addView(name, Ui.lp(0, Ui.WRAP, 1));
        TextView number = Ui.text(this, String.valueOf(count), 12.5f, R.color.muted);
        head.addView(number, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), 0, 0, dp(8), 0));
        TextView chevron = Ui.text(this, open ? "▾" : "▸", 14, R.color.muted);
        head.addView(chevron);
        head.setPadding(dp(12), dp(8), dp(14), dp(8));
        head.setContentDescription(label + ", " + count + (count == 1 ? " chat, " : " chats, ") + (open ? "open" : "closed"));
        head.setOnClickListener(v -> {
            getSharedPreferences("app", MODE_PRIVATE).edit().putBoolean("chatgroup." + key, !open).apply();
            renderChatRows();
        });
        return head;
    }

    /** One chat in the list: its name, and a button to delete it. */
    private View chatLine(JSONObject row) {
            String id = row.optString("id");
            boolean pinned = row.optBoolean("pinned");
            String name = row.optString("title").isEmpty() ? "New chat" : row.optString("title");
            CharSequence label = name;
            if (row.optBoolean("live")) {
                SpannableString marked = new SpannableString("●  " + name);
                marked.setSpan(new ForegroundColorSpan(Ui.color(this, R.color.accent)), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                label = marked;
            }
            TextView view = Ui.text(this, label, 15.5f, R.color.text);
            Ui.singleLine(view);
            view.setPadding(dp(12), dp(12), dp(4), dp(12));
            boolean current = id.equals(chatId);
            LinearLayout line = Ui.row(this);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setBackground(Ui.ripple(this, current ? Ui.round(this, Ui.color(this, R.color.surface2), 10) : null, 10));
            line.setClickable(true);
            line.setOnClickListener(v -> {
                closeDrawer();
                if (!id.equals(chatId)) openChat(id);
            });
            line.setOnLongClickListener(v -> {
                PopupMenu menu = new PopupMenu(this, view);
                menu.getMenu().add(0, 0, 0, pinned ? "Unpin" : "Pin to the top");
                menu.getMenu().add(0, 1, 1, "Delete");
                menu.setOnMenuItemClickListener(item -> {
                    if (item.getItemId() == 0) pinChat(id, !pinned);
                    else deleteChat(id, name);
                    return true;
                });
                menu.show();
                return true;
            });
            line.addView(view, Ui.lp(0, Ui.WRAP, 1));
            if (row.optBoolean("local")) {
                TextView where = Ui.text(this, "on phone", 12, R.color.muted);
                where.setContentDescription("kept on this phone");
                line.addView(where);
            }
            ImageView delete = Ui.iconButton(this, R.drawable.ic_close, "Delete " + name);
            delete.setAlpha(0.55f);
            delete.setPadding(dp(11), dp(11), dp(11), dp(11));
            delete.setOnClickListener(v -> deleteChat(id, name));
            line.addView(delete, Ui.lp(dp(40), dp(40)));
            return line;
    }

    /** Pinned chats stay at the top of the list, in the order they were pinned. */
    void pinChat(String id, boolean pinned) {
        call("PATCH", "/api/chats/" + id, Api.json("pinned", pinned), result -> {
            if (id.equals(chatId) && result.optJSONObject("chat") != null) chat = result.optJSONObject("chat");
            refreshChats();
        }, null);
    }

    /** Asked for in the list of chats: the cross at the end of a row, or a long press on it. */
    private void deleteChat(String id, String name) {
        String shown = name.length() > 60 ? name.substring(0, 60) + "…" : name;
        confirm("Delete “" + shown + "”? It cannot be brought back.", "Delete", () ->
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
            list.addView(view, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(14)));
            keep.add(m.id);
            if (m.id == notesAfter) {
                TextView mark = Ui.action(this, "↑ In notes for the model  ·  Read them");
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

    /** The button that goes to the newest message: there while the reader is somewhere earlier in the conversation. */
    private void paintJump() {
        jump.setVisibility(scroll.following() || messages.isEmpty() ? View.GONE : View.VISIBLE);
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
            text = "Making room: writing notes on the earlier messages…";
        } else if (answering || thinking) {
            text = ""; // the answer is growing, or the thoughts line counts
        } else if (l.searches.length() > 0) {
            text = "Reading the results…";
        } else if (l.onPhone) {
            text = l.reasoning.length() > 0 ? "" : "loading".equals(l.phase) ? "Loading the model on this phone…"
                    : "prompt".equals(l.phase) ? "Reading the conversation…" : "Starting…";
        } else if (l.reasoning.length() == 0) {
            if ("waking".equals(l.phase)) {
                text = "Waking the model…";
            } else if ("switching".equals(l.phase)) {
                text = "Waiting for the model switch to finish…";
            } else if ("prompt".equals(l.phase) && l.total > 0) {
                text = "Reading the conversation…" + (l.total > 2000 ? " " + Math.round(100.0 * l.done / Math.max(1, l.total)) + "%" : "");
            } else if (status != null && !"ready".equals(state())) {
                text = "Waiting for the model to be ready…";
            } else if (now - l.since > 4000) {
                text = "Waiting for the model (it may be busy with another request)…";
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
        sendButton.setContentDescription(writing ? "Stop" : "Send");
        boolean something = input.getText().toString().trim().length() > 0 || editing < 0 && (!files.isEmpty() || pendingSkill != null);
        boolean usable = writing || !sending && something;
        sendButton.setAlpha(usable ? 1f : 0.35f);
        // the phone's model takes one message at a time: nothing waits in line behind its reply
        boolean lines = writing && !live.onPhone && !toPhone();
        queueButton.setVisibility(lines && something && editing < 0 ? View.VISIBLE : View.GONE);
        queueButton.setAlpha(sending ? 0.35f : 1f);
        input.setHint(editing >= 0 ? "Edit your message" : lines ? "Message: sent when the reply is done"
                : toPhone() ? "Message to the model on this phone" : "Message, or / for commands");
        attachButton.setVisibility(editing >= 0 ? View.GONE : View.VISIBLE);
        fileBox.setVisibility(editing >= 0 || files.isEmpty() && pendingSkill == null ? View.GONE : View.VISIBLE);
        renderVoice();
    }

    /** The microphone and the line above the message box that says what the voice is doing. */
    private void renderVoice() {
        Voice voice = app.voice;
        boolean shown = prefs.voiceButton() && editing < 0 && voice.possible();
        micButton.setVisibility(shown ? View.VISIBLE : View.GONE);
        int state = voice.state();
        boolean listening = state == Voice.LISTENING, reading = state == Voice.IDLE && voice.speaking();
        int look = listening ? 1 : state == Voice.WRITING ? 2 : reading ? 3 : 0;
        if (look != micLook) {
            micLook = look;
            micButton.setImageResource(reading ? R.drawable.ic_stop : R.drawable.ic_mic);
            micButton.setColorFilter(Ui.color(this, listening ? R.color.on_accent : reading ? R.color.accent : R.color.muted));
            micButton.setBackground(listening ? Ui.round(this, Ui.color(this, R.color.accent), 20) : Ui.ripple(this, null, 20));
            micButton.setAlpha(state == Voice.WRITING ? 0.45f : 1f);
            micButton.setContentDescription(listening ? "Listening. Let go, or tap, to send" : state == Voice.WRITING ? "Writing down what you said. Tap to cancel"
                    : reading ? "Stop reading aloud" : "Hold to talk, or tap and talk");
        }
        String line = shown ? voice.line() : null;
        voiceLine.setVisibility(line == null ? View.GONE : View.VISIBLE);
        if (line != null && !line.contentEquals(voiceLine.getText())) voiceLine.setText(line);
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
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && slash != null && slash.shown() && !slash.covers(e)) {
            int[] at = new int[2];
            composer.getLocationOnScreen(at);
            if (e.getRawY() < at[1]) slash.dismiss();
        }
        return super.dispatchTouchEvent(e);
    }

    /** The files waiting to go with the next message, each with a rough size and a way to drop it. */
    private void renderFiles() {
        fileBox.removeAllViews();
        if (pendingSkill != null && editing < 0) {
            LinearLayout row = Ui.row(this);
            row.setBackground(Ui.round(this, Ui.color(this, R.color.surface2), 12, Ui.color(this, R.color.border)));
            row.setPadding(dp(12), dp(2), dp(2), dp(2));
            TextView name = Ui.text(this, "Skill: " + pendingSkill, 14.5f, R.color.text);
            Ui.singleLine(name);
            row.addView(name, Ui.lp(0, Ui.WRAP, 1));
            TextView what = Ui.text(this, "its instructions go along", 12.5f, R.color.muted);
            what.setPadding(dp(8), 0, dp(2), 0);
            row.addView(what);
            ImageView drop = Ui.iconButton(this, R.drawable.ic_close, "Without the skill");
            drop.setLayoutParams(Ui.lp(dp(36), dp(36)));
            drop.setPadding(dp(9), dp(9), dp(9), dp(9));
            drop.setOnClickListener(v -> {
                pendingSkill = null;
                renderFiles();
            });
            row.addView(drop);
            fileBox.addView(row, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(4)));
        }
        for (Attach file : files) {
            LinearLayout row = Ui.row(this);
            row.setBackground(Ui.round(this, Ui.color(this, R.color.surface2), 12, Ui.color(this, R.color.border)));
            row.setPadding(dp(12), dp(2), dp(2), dp(2));
            TextView name = Ui.text(this, file.name, 14.5f, R.color.text);
            Ui.singleLine(name);
            row.addView(name, Ui.lp(0, Ui.WRAP, 1));
            TextView size = Ui.text(this, "about " + Ui.shortCount(Math.max(1, file.tokens())) + " tokens", 12.5f, R.color.muted);
            size.setPadding(dp(8), 0, dp(2), 0);
            row.addView(size);
            ImageView drop = Ui.iconButton(this, R.drawable.ic_close, "Remove " + file.name);
            drop.setLayoutParams(Ui.lp(dp(36), dp(36)));
            drop.setPadding(dp(9), dp(9), dp(9), dp(9));
            drop.setOnClickListener(v -> {
                files.remove(file);
                renderFiles();
                renderComposer();
            });
            row.addView(drop);
            fileBox.addView(row, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(4)));
        }
        long context = status == null ? 0 : status.optLong("n_ctx", 0);
        long need = Attach.tokens(files);
        if (context > 0 && need > context * 0.8) {
            TextView warn = Ui.text(this, "These files are about " + Ui.shortCount(need) + " tokens and the model's context is "
                    + Ui.shortCount(context) + ": they may not fit.", 13, R.color.warn);
            warn.setPadding(dp(6), dp(2), dp(6), dp(2));
            fileBox.addView(warn);
        }
        fileBox.setVisibility(editing >= 0 || files.isEmpty() && pendingSkill == null ? View.GONE : View.VISIBLE);
    }

    /** The messages waiting for the reply in progress, each with a way to send it now or take it back. */
    private void renderQueue() {
        queueBox.removeAllViews();
        queueBox.setVisibility(queue.length() == 0 ? View.GONE : View.VISIBLE);
        if (queue.length() == 0) return;
        TextView head = Ui.text(this, live != null ? "Waiting for the reply to finish" : "Not sent yet", 12.5f, R.color.muted);
        head.setPadding(dp(6), 0, dp(6), dp(4));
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
            LinearLayout row = Ui.row(this);
            row.setBackground(Ui.round(this, Ui.color(this, R.color.surface2), 12, Ui.color(this, R.color.border)));
            row.setPadding(dp(12), dp(2), dp(2), dp(2));
            TextView what = Ui.text(this, text, 14.5f, R.color.text);
            Ui.singleLine(what);
            row.addView(what, Ui.lp(0, Ui.WRAP, 1));
            if (item.optBoolean("steer") && live != null) {
                TextView next = Ui.text(this, "next", 12.5f, R.color.accent);
                next.setPadding(dp(8), 0, dp(8), 0);
                row.addView(next);
            } else {
                TextView now = Ui.action(this, "Send now");
                now.setTextColor(Ui.color(this, R.color.accent));
                now.setOnClickListener(v -> call("POST", "/api/chats/" + chatId + "/queue/" + id + "/now", null, this::applyView, failure -> {
                    fail(failure);
                    resync();
                }));
                row.addView(now);
            }
            ImageView drop = Ui.iconButton(this, R.drawable.ic_close, "Do not send");
            drop.setLayoutParams(Ui.lp(dp(36), dp(36)));
            drop.setPadding(dp(9), dp(9), dp(9), dp(9));
            drop.setOnClickListener(v -> call("DELETE", "/api/chats/" + chatId + "/queue/" + id, null, result -> {
                // back in the box to change it, unless something else is being typed there
                if (input.getText().toString().trim().isEmpty()) setInput(result.optString("content"));
                if (count > 0) Ui.toast(this, "Taken back. Its files have to be attached again.");
                queue = result.optJSONArray("queue") == null ? new JSONArray() : result.optJSONArray("queue");
                renderQueue();
            }, failure -> {
                fail(failure);
                resync();
            }));
            row.addView(drop);
            queueBox.addView(row, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(4)));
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
            Ui.toast(this, live.onPhone ? "The phone's model is still writing. Stop it, or wait until it is done."
                    : "Wait until the reply is done, or stop it: the phone's model answers one message at a time.");
            return false;
        }
        if (!toPhone() && needSignIn) {
            Ui.toast(this, "Sign in to the server first (the model sheet has it), or let the model on this phone answer.");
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
            Ui.toast(this, "Skills are read by the model on the server. Take the skill off, or send this to the desktop model.");
            return false;
        }
        if (!toPhone() && LocalStore.isLocal(chatId) && editing >= 0) {
            Ui.toast(this, "This chat is kept on the phone. Edit it with the phone's model, or send a new message to move it to the server.");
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
                Ui.toast(this, failure.status == 0 ? "The server cannot be reached, so the desktop model cannot go on with this chat. The phone's model can."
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
            Ui.toast(this, text == null ? "This chat uses the general instructions again." : "Instructions set for this chat.");
        }, null), () -> {});
    }

    void loadPrompts() {
        api.get("/api/me", me -> {
            JSONObject values = me.optJSONObject("settings");
            JSONArray saved = values == null ? null : values.optJSONArray("prompts");
            if (!alive()) return;
            autoCompact = values == null || values.optBoolean("compact", true);
            if (values != null) app.phone.rememberInstructions(values.optString("system_prompt")); // they hold with no connection too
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
            Ui.toast(this, "Sign in to the server first (the model sheet has it), or let the model on this phone answer.");
            return;
        }
        if (toPhone() && chat == null) return;
        if (!toPhone() && LocalStore.isLocal(chatId)) {
            Ui.toast(this, "This chat is kept on the phone. The phone's model can answer again; a new message moves the chat to the server.");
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
        input.setText("");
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

    private String currentEffort() {
        if (chat == null) return prefs.effort();
        String value = Api.str(chat, "effort");
        return value == null ? "" : value;
    }

    private void renderEffort() {
        // the phone's model has thinking on or off (its template's switch), not the levels of the server's model
        effortView.setText("Thinking: " + (toPhone() ? app.phone.thinking() ? "On" : "Off" : effortLabel(currentEffort())) + "  ▾");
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
                one = "time".equals(tool[0]) ? "clock" : "desktop".equals(tool[0]) ? "desktop" : tool[0];
            }
            toolsView.setVisibility(View.VISIBLE);
            toolsView.setText("Tools: " + (on == 0 ? "off" : on == 1 ? one : on + " on") + "  ▾");
            toolsView.setTextColor(Ui.color(this, on == 0 ? R.color.muted : R.color.accent));
            return;
        }
        int on = 0;
        String one = "";
        for (int i = 0; i < sources.length(); i++) {
            JSONObject source = sources.optJSONObject(i);
            if (source == null || "off".equals(toolMode(source.optString("key")))) continue;
            on++;
            one = "web".equals(source.optString("kind")) ? "web" : "code".equals(source.optString("kind")) ? "code"
                    : source.optString("label").toLowerCase(java.util.Locale.ROOT);
        }
        toolsView.setVisibility(sources.length() > 0 ? View.VISIBLE : View.GONE);
        toolsView.setText("Tools: " + (on == 0 ? "off" : on == 1 ? one : on + " on") + "  ▾");
        toolsView.setTextColor(Ui.color(this, on == 0 ? R.color.muted : R.color.accent));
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
        String said = "off".equals(mode) ? "Web search is off for this chat."
                : "ask".equals(mode) ? "The model can ask to search the web in this chat. Nothing is searched until you allow it."
                : "The model can search the web in this chat without asking. What it searches for goes to " + webServiceName() + ".";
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
            Ui.toast(this, given ? "The microphone can be used now. Hold it and talk."
                    : "Without Android's microphone permission nothing can be heard. It is in Android's settings for this app.");
            return;
        }
        if (!Where.permissionAnswered(requestCode)) PhoneActions.permissionAnswered(requestCode);
    }

    void effortMenu() {
        if (toPhone()) {
            boolean on = app.phone.thinking();
            PopupMenu menu = new PopupMenu(this, effortView);
            menu.getMenu().add(0, 0, 0, "Off" + (on ? "" : "  ✓"));
            menu.getMenu().add(0, 1, 1, "On: the model thinks before it answers" + (on ? "  ✓" : ""));
            menu.setOnMenuItemClickListener(item -> {
                app.phone.setThinking(item.getItemId() == 1);
                renderEffort();
                return true;
            });
            menu.show();
            return;
        }
        List<String> values = effortValues();
        String current = currentEffort();
        if (!values.contains(current)) values.add(current);
        PopupMenu menu = new PopupMenu(this, effortView);
        for (int i = 0; i < values.size(); i++) {
            menu.getMenu().add(0, i, i, effortLabel(values.get(i)) + (values.get(i).equals(current) ? "  ✓" : ""));
        }
        menu.setOnMenuItemClickListener(item -> {
            setEffort(values.get(item.getItemId()));
            return true;
        });
        menu.show();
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
        if (compacting) {
            contextView.setText("Writing notes…");
        } else if (total == 0) {
            contextView.setText("");
        } else if (stats == null) {
            contextView.setText(Ui.shortCount(total) + " context");
        } else {
            long used = stats.optLong("prompt_tokens", 0) + stats.optLong("completion_tokens", 0);
            JSONObject notes = chat == null ? null : chat.optJSONObject("compaction");
            // notes written since that reply: its numbers are from before them
            if (notes != null && notes.optLong("upto") != stats.optLong("notes_upto") && notes.optLong("after") > 0) used = notes.optLong("after");
            contextView.setText(Math.min(100, Math.round(100.0 * used / total)) + "% of " + Ui.shortCount(total) + " context");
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
            case "stopping": return "stopping the model that runs now";
            case "restoring": return "it did not start, going back to the model that ran before";
            default: return "loading it into graphics memory";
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
        return (alone ? "Phone · " : "phone, ") + model.name + (phone.loaded() ? "" : alone ? " · not loaded" : ", not loaded");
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
        chipDot.setBackground(Ui.round(this, Ui.color(this, color), 4));
        footDot.setBackground(Ui.round(this, Ui.color(this, color), 4));
    }

    private void renderStatus() {
        tellPhone();
        paintDots();
        chipText.setText(stateText(true));
        ((View) chipText.getParent()).setContentDescription("Model: " + stateText(false) + ". Start, switch or stop it.");
        footModel.setText("Model: " + stateText(false));
        String state = state();
        if (toPhone()) {
            PhoneModels.Entry model = app.phone.models.active();
            emptySub.setText(!app.phone.available() ? LocalLlama.problem()
                    : model == null ? "No model is on this phone yet."
                    : model.name + " answers on this phone. " + (app.phone.loaded() ? "It is loaded." : "Your message loads it, which takes a moment.")
                    + " Nothing leaves the phone unless a tool you allow asks your server.");
        } else if (needSignIn) {
            emptySub.setText("Not signed in to the server. The model on this phone works without it.");
        } else if (!reachable) {
            emptySub.setText("The server cannot be reached right now.");
        } else if ("ready".equals(state)) {
            String mode = Api.str(status, "mode");
            long context = status.optLong("n_ctx", 0);
            String label = activeModel();
            emptySub.setText((label != null ? label + " is " : "The model is ") + (asleep() ? "asleep" : "running") + (mode != null ? " in " + mode + " mode" : "")
                    + (context > 0 ? " with " + Ui.count(context) + " tokens of context" : "") + "."
                    + (asleep() ? " Your message wakes it, which takes a moment." : ""));
        } else if ("down".equals(state)) {
            emptySub.setText("The model is not running.");
        } else {
            emptySub.setText(status == null ? "" : "The model is getting ready.");
        }
        // the one place a model is started from is its sheet: here, and behind the state in the top bar
        boolean startable = reachable && "down".equals(state) && status.optBoolean("control");
        emptyStart.setText(models() != null ? "Start a model…" : "Start the model…");
        if (toPhone()) {
            startable = app.phone.available() && app.phone.models.active() == null;
            emptyStart.setText("Get a model…");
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
        notice.removeAllViews();
        String text = null;
        LinearLayout buttons = Ui.row(this);
        String state = state();
        JSONObject job = status == null ? null : status.optJSONObject("job");
        // a model that is simply off has no notice: the top bar says so, and its sheet is where one is started
        if (editing >= 0) {
            text = "Editing an earlier message. Sending replaces it and everything after it."
                    + (editingFiles > 0 ? (editingFiles == 1 ? " Its attached file stays." : " Its " + editingFiles + " attached files stay.") : "");
            buttons.addView(noticeButton("Cancel", this::cancelEdit));
        } else if (needSignIn && !toPhone()) {
            text = "Not signed in to the server, so the desktop model cannot answer. The model on this phone can.";
            buttons.addView(noticeButton("Sign in", () -> openSetup(null)));
            buttons.addView(noticeButton("Use the phone's model", () -> setTarget(true)));
        } else if (toPhone()) {
            text = null; // the server's model is not the one that answers: what it is doing is in its sheet
        } else if ("starting".equals(state) && job != null) {
            String label = models() == null ? null : Api.str(job, "label");
            text = label != null
                    ? ("switch".equals(job.optString("action")) ? "Switching to " : "Starting ") + label + ": " + switchPhase(job) + "… " + Ui.seconds(job.optDouble("age", 0))
                    : "Starting the model (" + job.optString("mode") + ")… " + Ui.seconds(job.optDouble("age", 0));
        } else if (("ready".equals(state) || "down".equals(state)) && failedSwitch() != null) {
            JSONObject failed = failedSwitch();
            String back = Api.str(failed, "fell_back");
            text = failed.optString("error") + "." + (back != null ? " " + modelLabel(back) + " is running again." : "");
            buttons.addView(noticeButton("What went wrong?", () -> Sheets.model(this)));
            buttons.addView(noticeButton("OK", () -> {
                dismissedSwitch = failed.optDouble("started", 0);
                renderNotice();
            }));
        }
        notice.setVisibility(text == null ? View.GONE : View.VISIBLE);
        if (text == null) return;
        notice.addView(Ui.text(this, text, 14.5f, R.color.text));
        if ("starting".equals(state) && job != null) {
            notice.addView(Ui.bar(this, switchShare(job)), Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, dp(8), 0, 0));
        }
        if (buttons.getChildCount() > 0) notice.addView(buttons, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, dp(8), 0, 0));
    }

    private TextView noticeButton(String label, Runnable action) {
        TextView button = Ui.button(this, label, Ui.PLAIN);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        button.setPadding(dp(12), dp(8), dp(12), dp(8));
        button.setBackground(Ui.ripple(this, Ui.round(this, Ui.color(this, R.color.surface), 10, Ui.color(this, R.color.border)), 10));
        button.setOnClickListener(v -> action.run());
        button.setLayoutParams(Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), 0, 0, dp(8), 0));
        return button;
    }

    void startModel(String mode) {
        boolean running = "ready".equals(state());
        Runnable go = () -> call("POST", "/api/model/start", Api.json("mode", mode, "replace", running), result -> {
            setStatus(result);
            pollSoon();
        }, null);
        if (running) {
            confirm("Switch the model to " + mode + " mode? This stops the running model first, including anything it is answering right now on this phone or at the desk.", "Switch", go);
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
            confirm("Switch to " + what + "? The model that runs now is stopped first, including anything it is answering right now on this phone or at the desk. Loading takes about half a minute to a minute.", "Switch", go);
        } else {
            go.run();
        }
    }

    void stopModel() {
        confirm("Stop the model? Anything it is answering right now, on this phone or at the desk, ends.", "Stop the model",
                () -> call("POST", "/api/model/stop", null, result -> {
                    setStatus(result);
                    pollSoon();
                }, null));
    }

    // ---------------------------------------------------------------------------------------------
    // drawer
    private void openDrawer() {
        hideKeyboard();
        refreshChats();
        drawerOpen = true;
        drawer.setVisibility(View.VISIBLE);
        scrim.setVisibility(View.VISIBLE);
        drawer.animate().translationX(0).setDuration(170).withEndAction(null).start();
        scrim.animate().alpha(1).setDuration(170).withEndAction(null).start();
    }

    private void closeDrawer() {
        if (!drawerOpen) return;
        drawerOpen = false;
        drawer.animate().translationX(-drawerWidth()).setDuration(150).withEndAction(() -> {
            if (!drawerOpen) drawer.setVisibility(View.GONE);
        }).start();
        scrim.animate().alpha(0).setDuration(150).withEndAction(() -> {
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
            Ui.toast(this, "There is nothing to write notes on yet.");
            return;
        }
        if (live != null || sending || compacting) {
            Ui.toast(this, "Wait until the reply is finished.");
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
                    else if (notes != null) Ui.toast(this, "Notes written: " + Ui.count(notes.optLong("before")) + " → "
                            + Ui.count(notes.optLong("after")) + " tokens.");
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
