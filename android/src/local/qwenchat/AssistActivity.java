package local.qwenchat;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.PopupMenu;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The panel that comes up over whatever is on the screen when this app is the phone's digital
 * assistant and the assistant gesture is used: a message box that floats above the bottom edge,
 * and above it a card with the conversation. It never looks at the screen underneath.
 *
 * Every time it is called up it starts a new chat. The model may ask to search the web and has to
 * be allowed each time, unless the message itself asked for a search in plain words ({@link Web}).
 * A tap beside it puts it away; with the bubble turned on ({@link BubbleService}) a chat that has
 * something in it stays at the edge of the screen and can be brought back.
 */
public final class AssistActivity extends Activity implements MessageView.Host {
    /** The conversation's scroll view as in the app, stopping at a share of the screen so the panel never covers all of it. */
    private static final class Capped extends MainActivity.ChatScroll {
        Capped(Context c) {
            super(c);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            if (MeasureSpec.getMode(heightSpec) == MeasureSpec.EXACTLY) {
                super.onMeasure(widthSpec, heightSpec); // told how tall to be: the keyboard needs the room
                return;
            }
            int most = (int) (getResources().getDisplayMetrics().heightPixels * 0.5f);
            if (MeasureSpec.getMode(heightSpec) == MeasureSpec.AT_MOST) most = Math.min(most, MeasureSpec.getSize(heightSpec));
            super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(most, MeasureSpec.AT_MOST));
        }
    }

    private App app;
    private Api api;
    private Prefs prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());

    private String chatId;
    private final List<Msg> messages = new ArrayList<>();
    private final Map<Long, MessageView> views = new HashMap<>();
    private MainActivity.Live live;
    private boolean sending, renderQueued, alive, meLoaded, webAvailable;
    private String webService = "";
    /** Set by tapping the web chip: overrides what the words of the message say. Cleared after each send. */
    private Boolean webChoice;
    /** "Always in this chat" was answered: this chat searches without asking from then on. */
    private boolean always;
    /** There is text on the clipboard that has not been pasted here yet. */
    private boolean canPaste;
    private boolean closing, bubbled;
    /** Text selected in another app and sent here with "Ask": goes out with the next message. */
    private String quoted;
    /** The name for a chat that starts with selected text (or null: the server names it). */
    private String named;
    /** The thinking level of this panel's chats: its own setting, so quick questions can use a lower one. */
    private String effort = "";
    private JSONArray efforts;

    private LinearLayout stack, card, list, chips, pill;
    private Capped scroll;
    private EditText input;
    private ImageView sendButton;
    private TextView webChip, pasteChip, effortChip, quoteLabel, quoteText, hint;
    private LinearLayout quoteCard;
    private HorizontalScrollView chipScroll;
    private Glow.Edges edges;
    private Glow.Ring ring;

    // ---------------------------------------------------------------------------------------------
    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        overridePendingTransition(0, 0);
        app = (App) getApplication();
        api = app.api;
        prefs = app.prefs;
        alive = true;
        String back = chatToResume(getIntent());
        // brought back from the bubble to read the reply: the keyboard stays down until asked for
        if (back != null) {
            getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }
        effort = prefs.assistEffort();
        build();
        BubbleService.hide(this);
        quoted = selectedText(getIntent());
        renderComposer();
        if (prefs.server().isEmpty() || prefs.cookie() == null) {
            notConnected();
        } else {
            loadMe(null);
            if (back != null) resume(back);
        }
        greet(back == null);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        stack.animate().cancel();
        closing = false;
        BubbleService.hide(this);
        String back = chatToResume(intent);
        if (back != null && back.equals(chatId)) return;
        reset(); // the gesture again while the panel is up: a new chat
        quoted = selectedText(intent);
        renderComposer();
        if (back != null) resume(back);
        greet(back == null);
    }

    /** The chat the bubble was holding, when the panel was opened by a tap on it. */
    private static String chatToResume(Intent intent) {
        return intent != null && BubbleService.RESUME.equals(intent.getAction()) ? intent.getStringExtra("chat") : null;
    }

    /** The text that was selected in another app when "Ask" was chosen from its selection menu. */
    private static String selectedText(Intent intent) {
        if (intent == null || !Intent.ACTION_PROCESS_TEXT.equals(intent.getAction())) return null;
        CharSequence text = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT);
        return text == null || text.toString().trim().isEmpty() ? null : text.toString().trim();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (isChangingConfigurations()) return;
        // gone from the screen: the next gesture starts afresh. A reply still being written goes on
        // on the server; the bubble, or else the small service, says when it is done.
        if (!bubbled && live != null && live.asking == null && chatId != null) {
            ReplyService.watch(this, chatId, title(), live.seq);
        }
        stopFollowing();
        finish();
    }

    @Override
    protected void onDestroy() {
        alive = false;
        stopFollowing();
        ring.stop();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        close();
    }

    @Override
    public void onWindowFocusChanged(boolean has) {
        super.onWindowFocusChanged(has);
        if (has) lookAtClipboard(); // Android only says what is on the clipboard to the window in front
    }

    private String title() {
        for (Msg m : messages) if (m.isUser()) return m.content.length() > 60 ? m.content.substring(0, 60) + "…" : m.content;
        return "";
    }

    private int dp(float v) {
        return Ui.dp(this, v);
    }

    // ---------------------------------------------------------------------------------------------
    // the panel
    private void build() {
        FrameLayout root = new FrameLayout(this);
        root.setOnClickListener(v -> putAway()); // a tap beside the panel puts it away
        edges = new Glow.Edges(this);
        root.addView(edges, new FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH));

        stack = Ui.column(this);
        stack.setPadding(dp(10), dp(10), dp(10), dp(10));
        stack.setClipToPadding(false);
        stack.setClipChildren(false);
        int surface = Ui.color(this, R.color.surface);

        // the conversation: a card that floats above the message box, there once something was asked
        card = Ui.column(this);
        card.setBackground(Ui.round(this, surface, 24));
        card.setElevation(dp(6));
        card.setClipToOutline(true);
        card.setClickable(true);
        card.setVisibility(View.GONE);
        LinearLayout top = Ui.column(this);
        top.setPadding(dp(16), dp(8), dp(6), 0);
        View handle = new View(this);
        handle.setBackground(Ui.round(this, Ui.color(this, R.color.border), 2));
        LinearLayout.LayoutParams handleParams = Ui.lp(dp(36), dp(4));
        handleParams.gravity = Gravity.CENTER_HORIZONTAL;
        handleParams.rightMargin = dp(10);
        top.addView(handle, handleParams);
        LinearLayout head = Ui.row(this);
        head.addView(Ui.text(this, getString(R.string.app_name), 13, R.color.muted), Ui.lp(0, Ui.WRAP, 1));
        if (BubbleService.usable(this)) {
            ImageView small = Ui.iconButton(this, R.drawable.ic_bubble, "Keep as a bubble");
            small.setColorFilter(Ui.color(this, R.color.muted));
            small.setOnClickListener(v -> putAway());
            head.addView(small, Ui.lp(dp(40), dp(40)));
        }
        ImageView close = Ui.iconButton(this, R.drawable.ic_close, "Close");
        close.setColorFilter(Ui.color(this, R.color.muted));
        close.setOnClickListener(v -> close());
        head.addView(close, Ui.lp(dp(40), dp(40)));
        top.addView(head, Ui.lp(Ui.MATCH, Ui.WRAP));
        top.setOnTouchListener(new View.OnTouchListener() { // pulled down: put away; pulled up: the whole app
            private float from;

            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    from = e.getRawY();
                } else if (e.getActionMasked() == MotionEvent.ACTION_UP) {
                    if (e.getRawY() - from > dp(48)) putAway();
                    else if (from - e.getRawY() > dp(48)) openInApp();
                }
                return true;
            }
        });
        card.addView(top, Ui.lp(Ui.MATCH, Ui.WRAP));

        scroll = new Capped(this);
        list = Ui.column(this);
        list.setPadding(dp(16), dp(2), dp(16), dp(8));
        scroll.addView(list, new ScrollView.LayoutParams(Ui.MATCH, Ui.WRAP));
        // as tall as the conversation up to its cap, and the first to give way when the keyboard needs the room
        card.addView(scroll, Ui.lp(Ui.MATCH, 0, 1));
        stack.addView(card, Ui.margins(Ui.lp(Ui.MATCH, 0, 1), 0, 0, 0, dp(8)));

        hint = Ui.text(this, "", 14, R.color.text);
        hint.setVisibility(View.GONE);
        hint.setBackground(Ui.round(this, surface, 18));
        hint.setElevation(dp(4));
        hint.setClickable(true);
        hint.setPadding(dp(16), dp(12), dp(16), dp(12));
        stack.addView(hint, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(8)));

        // text selected in another app, waiting to go out with the question
        quoteCard = Ui.row(this);
        quoteCard.setBackground(Ui.round(this, surface, 18));
        quoteCard.setElevation(dp(4));
        quoteCard.setClickable(true);
        quoteCard.setVisibility(View.GONE);
        quoteCard.setPadding(dp(16), dp(10), dp(4), dp(10));
        LinearLayout quote = Ui.column(this);
        quoteLabel = Ui.text(this, "", 12.5f, R.color.muted);
        quote.addView(quoteLabel);
        quoteText = Ui.text(this, "", 14, R.color.text);
        quoteText.setMaxLines(3);
        quoteText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        quote.addView(quoteText, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, dp(2), 0, 0));
        quoteCard.addView(quote, Ui.lp(0, Ui.WRAP, 1));
        ImageView drop = Ui.iconButton(this, R.drawable.ic_close, "Leave the selected text out");
        drop.setColorFilter(Ui.color(this, R.color.muted));
        drop.setOnClickListener(v -> {
            quoted = null;
            renderComposer();
        });
        quoteCard.addView(drop, Ui.lp(dp(40), dp(40)));
        stack.addView(quoteCard, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(8)));

        // small buttons above the message box; they scroll sideways when there are more than fit
        chips = Ui.row(this);
        chips.setPadding(dp(4), dp(4), dp(4), dp(6));
        pasteChip = chip("Paste clipboard");
        pasteChip.setOnClickListener(v -> paste());
        chips.addView(pasteChip, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), 0, 0, dp(8), 0));
        effortChip = chip("");
        effortChip.setOnClickListener(v -> effortMenu());
        chips.addView(effortChip, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), 0, 0, dp(8), 0));
        webChip = chip("");
        webChip.setOnClickListener(v -> {
            webChoice = !searchAllowed();
            renderComposer();
        });
        chips.addView(webChip, Ui.lp(Ui.WRAP, Ui.WRAP));
        chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipScroll.setClipToPadding(false);
        chipScroll.addView(chips, new FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP));
        stack.addView(chipScroll, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(2)));

        // the message box
        pill = Ui.row(this);
        pill.setGravity(Gravity.BOTTOM);
        ring = new Glow.Ring(this, surface, 26);
        pill.setBackground(ring);
        pill.setElevation(dp(8));
        pill.setClickable(true);
        pill.setPadding(dp(4), dp(3), dp(6), dp(3));
        ImageView open = Ui.iconButton(this, R.drawable.ic_open, "Open in the app");
        open.setColorFilter(Ui.color(this, R.color.muted));
        open.setPadding(dp(10), dp(10), dp(10), dp(10));
        open.setOnClickListener(v -> openInApp());
        pill.addView(open, Ui.margins(Ui.lp(dp(42), dp(42)), 0, 0, 0, dp(2)));
        input = new EditText(this);
        input.setBackground(null);
        input.setHint("Ask");
        input.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f);
        input.setTextColor(Ui.color(this, R.color.text));
        input.setHintTextColor(Ui.color(this, R.color.muted));
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        Ui.noLearning(input);
        input.setMaxLines(5);
        input.setMinHeight(dp(46));
        input.setGravity(Gravity.CENTER_VERTICAL);
        input.setPadding(dp(4), dp(10), dp(6), dp(10));
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                renderComposer();
            }
        });
        pill.addView(input, Ui.lp(0, Ui.WRAP, 1));
        sendButton = new ImageView(this);
        sendButton.setPadding(dp(9), dp(9), dp(9), dp(9));
        sendButton.setColorFilter(Ui.color(this, R.color.on_accent));
        sendButton.setBackground(Ui.ripple(this, Ui.round(this, Ui.color(this, R.color.accent), 20), 20));
        sendButton.setOnClickListener(v -> {
            if (live != null) stop();
            else send();
        });
        pill.addView(sendButton, Ui.margins(Ui.lp(dp(40), dp(40)), 0, 0, 0, dp(3)));
        stack.addView(pill, Ui.lp(Ui.MATCH, Ui.WRAP));

        root.addView(stack, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP, Gravity.BOTTOM));
        setContentView(root);
        input.requestFocus();
        renderComposer();
    }

    private TextView chip(String label) {
        TextView t = Ui.text(this, label, 13, R.color.text);
        t.setPadding(dp(13), dp(7), dp(13), dp(7));
        t.setBackground(Ui.ripple(this, Ui.round(this, Ui.color(this, R.color.surface), 16, Ui.color(this, R.color.border)), 16));
        t.setElevation(dp(3));
        t.setClickable(true);
        t.setFocusable(true);
        Ui.singleLine(t);
        return t;
    }

    /** The panel rises into place; when it was called up by the gesture the edges of the screen light up for a moment. */
    private void greet(boolean called) {
        stack.setAlpha(0f);
        stack.setTranslationY(dp(26));
        stack.animate().alpha(1f).translationY(0).setDuration(180).setInterpolator(new DecelerateInterpolator()).start();
        pill.setScaleX(0.55f);
        pill.animate().scaleX(1f).setDuration(260).setInterpolator(new OvershootInterpolator(1.4f)).start();
        if (!called) return;
        edges.play();
        ring.flash();
        stack.post(() -> stack.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK));
    }

    /** Away for good: the chat stays in the app. */
    private void close() {
        if (closing) return;
        closing = true;
        hideKeyboard();
        stack.animate().alpha(0f).translationY(dp(20)).setDuration(130).withEndAction(this::leave).start();
    }

    private void leave() {
        finish();
        overridePendingTransition(0, 0);
    }

    /** A tap beside the panel: a chat with something in it stays as a bubble where that is turned on. */
    private void putAway() {
        if (closing) return;
        if (chatId != null && !messages.isEmpty() && BubbleService.usable(this)) {
            boolean asking = live != null && live.asking != null;
            bubbled = true;
            BubbleService.show(this, chatId, live != null && !asking, live == null ? 0 : live.seq, asking);
        }
        close();
    }

    private void notConnected() {
        unusable("Open the app and connect it to your server first.");
    }

    /** Nothing can be asked from here until something is done in the app. */
    private void unusable(String why) {
        input.setEnabled(false);
        sendButton.setVisibility(View.GONE);
        hint.setText(why);
        hint.setVisibility(View.VISIBLE);
        renderComposer();
        hideKeyboard();
    }

    private void hideKeyboard() {
        ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(stack.getWindowToken(), 0);
    }

    private void openInApp() {
        Intent intent = new Intent(this, MainActivity.class).setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (chatId != null) intent.putExtra("chat", chatId);
        startActivity(intent);
        finish();
    }

    private void lookAtClipboard() {
        boolean text = false;
        try {
            ClipboardManager clipboard = getSystemService(ClipboardManager.class);
            ClipDescription what = clipboard.hasPrimaryClip() ? clipboard.getPrimaryClipDescription() : null;
            // only what kind of thing is there; the text itself is read when "Paste" is tapped
            text = what != null && (what.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) || what.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML));
        } catch (RuntimeException ignored) {
            // no clipboard to look at
        }
        canPaste = text;
        renderComposer();
    }

    private void paste() {
        CharSequence text = null;
        try {
            ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
            if (clip != null && clip.getItemCount() > 0) text = clip.getItemAt(0).coerceToText(this);
        } catch (RuntimeException ignored) {
            // nothing to paste
        }
        canPaste = false;
        if (text != null && text.length() > 0) {
            int from = Math.max(0, input.getSelectionStart()), to = Math.max(from, input.getSelectionEnd());
            input.getText().replace(from, to, text.toString());
            input.requestFocus();
            ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(input, 0);
        }
        renderComposer();
    }

    /** Back to an empty panel and a chat that does not exist yet. */
    private void reset() {
        stopFollowing();
        live = null;
        chatId = null;
        sending = false;
        webChoice = null;
        always = false;
        bubbled = false;
        quoted = null;
        effort = prefs.assistEffort();
        scroll.follow(false);
        messages.clear();
        views.clear();
        input.setText("");
        render();
        if (hasWindowFocus()) lookAtClipboard();
        if (input.isEnabled()) {
            input.requestFocus();
            ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(input, 0);
        }
    }

    /** The chat the bubble was holding, as it is now. */
    private void resume(String id) {
        chatId = id;
        call("GET", "/api/chats/" + id, null, view -> {
            JSONObject chat = view.optJSONObject("chat");
            always = chat != null && "auto".equals(chat.optString("web_search"));
            String level = chat == null ? null : Api.str(chat, "effort");
            effort = level == null ? "" : level;
            applyView(view);
        }, failure -> {
            if (failure.status == 404) reset(); // deleted in the meantime
            else fail(failure);
        });
    }

    /** Whether the searches of the next reply are allowed without asking. */
    private boolean searchAllowed() {
        if (!webAvailable) return false;
        if (always) return true;
        return webChoice != null ? webChoice : Web.asksForSearch(input.getText().toString());
    }

    private void renderComposer() {
        boolean writing = live != null;
        boolean can = writing || !sending && (quoted != null || input.getText().toString().trim().length() > 0);
        sendButton.setImageResource(writing ? R.drawable.ic_stop : R.drawable.ic_send);
        sendButton.setContentDescription(writing ? "Stop" : "Send");
        sendButton.setAlpha(can ? 1f : 0.4f);
        ring.setWorking(writing || sending);
        boolean usable = input.isEnabled() && !writing;
        boolean allowed = searchAllowed();
        webChip.setVisibility(webAvailable ? View.VISIBLE : View.GONE);
        webChip.setText(always ? "Web: allowed in this chat" : allowed ? "Web: allowed for this message" : "Web: asks first");
        webChip.setClickable(!always);
        webChip.setTextColor(Ui.color(this, allowed ? R.color.accent : R.color.text));
        pasteChip.setVisibility(canPaste ? View.VISIBLE : View.GONE);
        effortChip.setText("Thinking: " + MainActivity.effortLabel(effort) + "  ▾");
        chipScroll.setVisibility(usable ? View.VISIBLE : View.GONE);
        quoteCard.setVisibility(usable && quoted != null ? View.VISIBLE : View.GONE);
        if (quoted != null) {
            quoteLabel.setText("Selected text  ·  " + Ui.count(quoted.length()) + " characters");
            quoteText.setText(quoted.length() > 600 ? quoted.substring(0, 600) : quoted);
        }
        input.setHint(quoted != null ? "Ask about the selected text" : "Ask");
    }

    /** The thinking levels the model knows, as in the app; the choice is kept for the panel alone. */
    private void effortMenu() {
        List<String> values = new ArrayList<>();
        values.add("");
        for (int i = 0; efforts != null && i < efforts.length(); i++) {
            if (!"none".equals(efforts.optString(i))) values.add(efforts.optString(i));
        }
        values.add("none");
        if (!values.contains(effort)) values.add(effort);
        PopupMenu menu = new PopupMenu(this, effortChip);
        for (int i = 0; i < values.size(); i++) {
            menu.getMenu().add(0, i, i, MainActivity.effortLabel(values.get(i)) + (values.get(i).equals(effort) ? "  ✓" : ""));
        }
        menu.setOnMenuItemClickListener(item -> {
            effort = values.get(item.getItemId());
            prefs.setAssistEffort(effort);
            renderComposer();
            // a chat that is already going thinks at the new level from its next reply on
            if (chatId != null) {
                call("PATCH", "/api/chats/" + chatId, Api.json("effort", effort.isEmpty() ? null : effort), result -> {}, this::fail);
            }
            return true;
        });
        menu.show();
    }

    // ---------------------------------------------------------------------------------------------
    // talking to the server
    private void call(String method, String path, JSONObject body, Api.Ok ok, Api.Err err) {
        api.call(method, path, body, result -> {
            if (alive) ok.run(result);
        }, failure -> {
            if (alive) err.run(failure);
        });
    }

    private void fail(Api.Failure failure) {
        sending = false;
        if (failure.status == 401) {
            unusable("The app is signed out. Open it and sign in again.");
            return;
        } else {
            Ui.toast(this, failure.getMessage());
        }
        renderComposer();
    }

    /** Learns whether the server lets chats search the web. {@code then} runs afterwards either way. */
    private void loadMe(Runnable then) {
        call("GET", "/api/me", null, me -> {
            JSONObject web = me.optJSONObject("web_search");
            webAvailable = web != null && web.optBoolean("available");
            webService = web == null ? "" : web.optString("service");
            meLoaded = true;
            renderComposer();
            call("GET", "/api/status", null, status -> efforts = status.optJSONArray("efforts"), failure -> {});
            if (then != null) then.run();
        }, failure -> {
            if (then != null) fail(failure);
            else if (failure.status == 401) fail(failure);
        });
    }

    private void send() {
        String text = input.getText().toString();
        if (text.trim().isEmpty() && quoted == null || sending || live != null) return;
        named = null;
        if (quoted != null) {
            // the chat is named after the question alone, where there is one
            String name = (text.trim().isEmpty() ? quoted : text).trim().replaceAll("\\s+", " ");
            named = name.length() > 60 ? name.substring(0, 60) + "…" : name;
            // the question first, then the selected text between marks that leave it as it was
            text = text.trim().isEmpty() ? quoted : text.trim() + "\n\n\"\"\"\n" + quoted + "\n\"\"\"";
        }
        final String message = text;
        sending = true;
        renderComposer();
        hideKeyboard(); // the reply gets the room, and more of what is underneath stays in view
        if (!meLoaded) loadMe(() -> withChat(message));
        else withChat(message);
    }

    /** A new chat for the first message: the model may ask to search, and thinks as hard as in the app. */
    private void withChat(String text) {
        if (chatId != null) {
            post(text);
            return;
        }
        call("POST", "/api/chats", null, view -> {
            JSONObject chat = view.optJSONObject("chat");
            chatId = chat == null ? null : chat.optString("id");
            if (chatId == null) {
                sending = false;
                renderComposer();
                return;
            }
            JSONObject wanted = new JSONObject();
            try {
                if (!effort.isEmpty()) wanted.put("effort", effort);
                if (named != null) wanted.put("title", named);
                if (webAvailable) wanted.put("web_search", "ask");
            } catch (JSONException ignored) {
                // neither value can be refused
            }
            if (wanted.length() == 0) post(text);
            else call("PATCH", "/api/chats/" + chatId, wanted, result -> post(text), this::fail);
        }, this::fail);
    }

    private void post(String text) {
        JSONObject body = Api.json("content", text);
        try {
            // the message asked for a search in plain words: that is the permission for this one reply
            if (searchAllowed()) body.put("search", "allow");
        } catch (JSONException ignored) {
            // a string is always accepted
        }
        call("POST", "/api/chats/" + chatId + "/send", body, view -> {
            sending = false;
            webChoice = null;
            quoted = null;
            input.setText("");
            scroll.follow(false);
            applyView(view);
        }, this::fail);
    }

    private void stop() {
        if (chatId != null) call("POST", "/api/chats/" + chatId + "/stop", null, result -> {}, failure -> {});
    }

    @Override
    public void edit(Msg message) {
        // messages are not edited here; "Open in app" has that
    }

    @Override
    public void regenerate() {
        if (chatId == null || live != null || sending) return;
        sending = true;
        call("POST", "/api/chats/" + chatId + "/send", Api.json("regenerate", true), view -> {
            sending = false;
            scroll.follow(false);
            applyView(view);
        }, this::fail);
    }

    @Override
    public void answerSearch(int index, boolean allow, boolean always) {
        MainActivity.Live l = live;
        if (l == null || chatId == null || l.askIndex != index) return;
        JSONObject asked = l.asking;
        boolean position = allow && Where.needed(asked);
        l.asking = null;
        l.askIndex = -1;
        if (position) l.running = asked;
        paintLive();
        this.always |= always;
        String id = chatId;
        JSONObject body = Api.json("index", index, "allow", allow);
        try {
            if (always) body.put("always", true);
        } catch (JSONException ignored) {
            // a boolean is always accepted
        }
        if (position) Where.fill(this, asked, body, () -> sendAnswer(id, body));
        else sendAnswer(id, body);
    }

    private void sendAnswer(String id, JSONObject body) {
        call("POST", "/api/chats/" + id + "/tool", body, result -> {}, failure -> {
            supplying = null;
            Ui.toast(this, failure.getMessage());
            if (id.equals(chatId)) resync();
        });
    }

    private String supplying;

    /** A call that needs the phone's position and is allowed already: the position is sent without a question. */
    private void supply(MainActivity.Live l, JSONObject asking) {
        String id = chatId;
        int index = asking.optInt("i", -1);
        String key = id + ":" + l.messageId + ":" + index;
        if (id == null || key.equals(supplying) || !Where.needed(asking)) return;
        supplying = key;
        JSONObject body = Api.json("index", index, "allow", true);
        Where.fill(this, asking, body, () -> sendAnswer(id, body));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        Where.permissionAnswered(requestCode);
    }

    private void resync() {
        if (chatId != null) call("GET", "/api/chats/" + chatId, null, this::applyView, this::fail);
    }

    // ---------------------------------------------------------------------------------------------
    // the conversation and the reply being written
    private void applyView(JSONObject view) {
        stopFollowing();
        messages.clear();
        JSONArray rows = view.optJSONArray("messages");
        for (int i = 0; rows != null && i < rows.length(); i++) {
            JSONObject row = rows.optJSONObject(i);
            if (row != null) messages.add(Msg.from(row));
        }
        live = null;
        JSONObject now = view.optJSONObject("live");
        if (now != null) {
            MainActivity.Live l = new MainActivity.Live();
            l.messageId = now.optLong("message_id");
            l.seq = now.optInt("seq");
            l.phase = now.optString("phase");
            JSONObject asking = now.optJSONObject("asking");
            if (asking != null && "need".equals(asking.optString("state"))) {
                l.running = asking;
                supply(l, asking);
            } else if (asking != null) {
                l.asking = asking;
                l.askIndex = asking.optInt("i", -1);
            }
            for (Msg m : messages) {
                if (m.id != l.messageId) continue;
                l.content.append(m.content);
                l.reasoning.append(m.reasoning);
                for (int k = 0; k < m.searches.length(); k++) l.searches.put(m.searches.opt(k));
            }
            live = l;
        }
        render();
        if (live != null) {
            final MainActivity.Live mine = live;
            mine.cancel = api.follow(chatId, mine.seq, event -> live != mine || !alive || onEvent(mine, event), () -> {});
        }
    }

    private void stopFollowing() {
        if (live != null && live.cancel != null) live.cancel.set(true);
    }

    private boolean onEvent(MainActivity.Live l, JSONObject event) {
        l.seq++;
        switch (event.optString("t")) {
            case "c":
                l.content.append(event.optString("d"));
                paintLive();
                queueRender();
                return false;
            case "answer":
                // a line the model wrote before a tool call was a step, not the answer: the answer as it now stands
                l.content.setLength(0);
                l.content.append(event.optString("d"));
                paintLive();
                queueRender();
                return false;
            case "r":
                l.reasoning.append(event.optString("d"));
                if (l.view != null) l.view.liveThought(event.optString("d"));
                paintLive();
                return false;
            case "phase":
                l.phase = event.optString("v");
                paintLive();
                return false;
            case "p":
                l.phase = "prompt";
                l.done = event.optInt("done");
                l.total = event.optInt("total");
                paintLive();
                return false;
            case "s": {
                String state = event.optString("state");
                boolean running = "run".equals(state), asking = "ask".equals(state), need = "need".equals(state);
                l.running = running || need ? event : null;
                l.asking = asking ? event : null;
                l.askIndex = asking ? event.optInt("i", -1) : -1;
                if (asking) {
                    scroll.follow(false);
                    hideKeyboard(); // room for the question and its buttons
                }
                if (!running && !asking && !need) l.searches = MainActivity.withCall(l, event);
                else if (Api.str(event, "detail") != null) l.details.put(event.optInt("i", -1), event.optString("detail"));
                if (need) supply(l, event);
                paintLive();
                return false;
            }
            case "end":
                for (Msg m : messages) {
                    if (m.id != l.messageId) continue;
                    m.content = l.content.toString();
                    m.reasoning = l.reasoning.toString();
                    m.status = event.optString("status", "done");
                    m.error = Api.str(event, "error");
                    m.searches = l.searches;
                    if (event.optJSONObject("stats") != null) m.stats = event.optJSONObject("stats");
                }
                live = null;
                render();
                if (event.optBoolean("next")) resync(); // a message that was waiting (sent from the app) is being answered
                return true;
            case "idle":
                live = null;
                resync();
                return true;
            default:
                return false;
        }
    }

    private void queueRender() {
        if (renderQueued) return;
        renderQueued = true;
        ui.postDelayed(() -> {
            renderQueued = false;
            if (live == null || live.view == null) return;
            live.view.liveContent(live.content.toString());
        }, 90);
    }

    private void paintLive() {
        MainActivity.Live l = live;
        if (l == null || l.view == null) return;
        l.view.showSearches(l.searches, l.running, l.asking, l.askIndex, webService);
        String think = l.reasoning.length() == 0 ? null : l.content.length() > 0 || l.asking != null ? "Thoughts" : "Thinking…";
        // what the reply waits for gets a line of its own only when nothing else shows that it is going on
        String text = "";
        if (l.running == null && l.asking == null && l.content.length() == 0) {
            if ("compacting".equals(l.phase)) text = "Making room…";
            else if ("Thinking…".equals(think)) text = "";
            else if (l.searches.length() > 0) text = "Reading the results…";
            else if (l.reasoning.length() == 0) text = "waking".equals(l.phase) ? "Waking the model…" : "switching".equals(l.phase) ? "Switching the model…" : "prompt".equals(l.phase) ? "Reading…" : "Starting…";
        }
        l.view.liveLabels(think, text);
    }

    private View bubble(Msg m) {
        LinearLayout row = Ui.column(this);
        row.setGravity(Gravity.END);
        TextView text = Ui.text(this, m.content, 15.5f, R.color.text);
        text.setLineSpacing(0, 1.25f);
        text.setMaxLines(6);
        text.setBackground(Ui.round(this, Ui.color(this, R.color.user_bubble), 16));
        text.setPadding(dp(12), dp(8), dp(12), dp(8));
        text.setMaxWidth((int) (getResources().getDisplayMetrics().widthPixels * 0.8f));
        row.addView(text, Ui.lp(Ui.WRAP, Ui.WRAP));
        return row;
    }

    private void render() {
        list.removeAllViews();
        long lastReply = -1;
        for (Msg m : messages) if (!m.isUser()) lastReply = m.id;
        for (Msg m : messages) {
            if (m.isUser()) {
                list.addView(bubble(m), Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(10)));
                continue;
            }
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
                }
            } else {
                view.showFinished(m.id == lastReply && live == null);
            }
            list.addView(view, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, 0, 0, dp(10)));
        }
        card.setVisibility(messages.isEmpty() ? View.GONE : View.VISIBLE);
        paintLive();
        renderComposer();
    }
}
