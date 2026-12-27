package com.seldomsolemn.disconnect;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * The voices page: every voice of the voices file, with a search, filters for the accent, the gender and the tone,
 * and a sample of each. Tapping a voice chooses it and says a sample of it; the page stays open, so that voices
 * can be tried one after the other. Back leads back to the voice sheet, which then shows the chosen voice.
 */
public final class VoicesActivity extends Activity implements Voice.Listener {
    private App app;
    private Voice voice;
    private final String[] chosen = new String[VoiceCatalog.FACETS.length];
    private String query = "";
    /** Saved across a turn of the phone: the search and the filters. */
    private static final String[] KEYS = {"query", "accent", "gender", "tone"};

    private EditText search;
    private ImageView clear;
    private LinearLayout[] chips;
    private LinearLayout list;
    private TextView empty;
    private final List<Row> rows = new ArrayList<>();
    private String drawn = "";

    private static final class Row {
        final String name;
        final ImageView play, check;

        Row(String name, ImageView play, ImageView check) {
            this.name = name;
            this.play = play;
            this.check = check;
        }
    }

    static void open(Context c) {
        c.startActivity(new Intent(c, VoicesActivity.class));
    }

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
        voice = app.voice;
        if (saved != null) {
            query = saved.getString(KEYS[0], "");
            for (int f = 0; f < chosen.length; f++) chosen[f] = saved.getString(KEYS[f + 1]);
        }
        build();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString(KEYS[0], query);
        for (int f = 0; f < chosen.length; f++) out.putString(KEYS[f + 1], chosen[f]);
    }

    @Override
    protected void onStart() {
        super.onStart();
        voice.attach(this); // a sample is only said while a screen of the app is in front
        voice.warm();
        drawn = "";
        paint();
    }

    @Override
    protected void onStop() {
        super.onStop();
        voice.stopPreview(); // leaving the page, or the app, ends a sample
        voice.detach(this);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        voice.stopPreview();
        super.onBackPressed();
    }

    // ---- Voice.Listener --------------------------------------------------------------------------------
    @Override
    public void voiceChanged() {
        runOnUiThread(this::paint);
    }

    @Override
    public boolean heard(String text) {
        return true; // the microphone is not opened here
    }

    @Override
    public void voiceNeeds(String what) {
    }

    // ---- the screen ------------------------------------------------------------------------------------
    private int dp(float v) {
        return Ui.dp(this, v);
    }

    private void build() {
        int wide = getResources().getConfiguration().screenWidthDp;
        int side = Math.max(dp(12), dp((wide - 680) / 2f));

        LinearLayout root = Ui.column(this);
        root.setBackgroundColor(Ui.color(this, R.color.bg));

        // the top bar: back in a circle, the name in the middle
        FrameLayout bar = new FrameLayout(this);
        ImageView back = Ui.iconButton(this, R.drawable.ic_back, "Back");
        back.setBackground(Ui.ripple(this, Ui.round(this, Ui.color(this, R.color.surface2), 24), 24));
        back.setOnClickListener(v -> {
            voice.stopPreview();
            finish();
        });
        bar.addView(back, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.START | Gravity.CENTER_VERTICAL));
        TextView title = Ui.heading(this, "Voice");
        title.setGravity(Gravity.CENTER);
        bar.addView(title, new FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP, Gravity.CENTER));
        root.addView(bar, Ui.margins(Ui.lp(Ui.MATCH, dp(56)), side, dp(4), side, 0));

        // the search
        LinearLayout field = Ui.row(this);
        field.setBackground(Ui.round(this, Ui.color(this, R.color.surface2), 26));
        field.setMinimumHeight(dp(52));
        field.addView(Ui.icon(this, R.drawable.ic_search, R.color.muted), Ui.margins(Ui.lp(dp(22), dp(22)), dp(16), 0, dp(10), 0));
        search = new EditText(this);
        search.setHint("Search voices");
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setSingleLine(true);
        search.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16);
        search.setTextColor(Ui.color(this, R.color.text));
        search.setHintTextColor(Ui.color(this, R.color.muted));
        search.setBackground(null);
        search.setPadding(0, dp(12), dp(4), dp(12));
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        search.setOnEditorActionListener((v, action, event) -> {
            ((InputMethodManager) getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(search.getWindowToken(), 0);
            search.clearFocus();
            return true;
        });
        if (!query.isEmpty()) search.setText(query);
        field.addView(search, Ui.lp(0, Ui.WRAP, 1));
        clear = Ui.iconButton(this, R.drawable.ic_close, "Clear the search");
        clear.setVisibility(query.isEmpty() ? View.GONE : View.VISIBLE);
        clear.setOnClickListener(v -> {
            search.setText("");
            search.requestFocus();
        });
        field.addView(clear, Ui.margins(Ui.lp(dp(48), dp(48)), 0, 0, dp(2), 0));
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                query = s.toString();
                clear.setVisibility(query.isEmpty() ? View.GONE : View.VISIBLE);
                paint();
            }
        });
        root.addView(field, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), side + dp(4), dp(8), side + dp(4), 0));

        // the filters
        LinearLayout chipRow = Ui.row(this);
        chips = new LinearLayout[VoiceCatalog.FACETS.length];
        for (int f = 0; f < chips.length; f++) {
            int facet = f;
            LinearLayout chip = Ui.row(this);
            chip.setPadding(dp(16), 0, dp(12), 0);
            chip.setMinimumHeight(dp(40));
            TextView words = Ui.text(this, "", 14, R.color.text);
            Ui.medium(words);
            Ui.singleLine(words);
            chip.addView(words);
            chip.addView(Ui.icon(this, R.drawable.ic_expand, R.color.muted), Ui.margins(Ui.lp(dp(18), dp(18)), dp(4), 0, 0, 0));
            Ui.tappable(chip);
            chip.setOnClickListener(v -> filterMenu(facet, chip));
            chips[f] = chip;
            chipRow.addView(chip, Ui.margins(Ui.lp(Ui.WRAP, dp(40)), 0, 0, dp(8), 0));
        }
        HorizontalScrollView chipScroll = new HorizontalScrollView(this);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipScroll.addView(chipRow, new FrameLayout.LayoutParams(Ui.WRAP, Ui.WRAP));
        root.addView(chipScroll, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), side + dp(4), dp(12), side + dp(4), 0));

        // the voices
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout inside = Ui.column(this);
        inside.setPadding(side + dp(4), dp(4), side + dp(4), dp(24));
        list = Rows.card(this);
        inside.addView(list, Ui.lp(Ui.MATCH, Ui.WRAP));
        empty = Ui.text(this, "", 15, R.color.muted);
        empty.setGravity(Gravity.CENTER_HORIZONTAL);
        empty.setPadding(dp(8), dp(24), dp(8), 0);
        inside.addView(empty, Ui.lp(Ui.MATCH, Ui.WRAP));
        scroll.addView(inside, new FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        root.addView(scroll, Ui.lp(Ui.MATCH, 0, 1));

        setContentView(root);
    }

    private void filterMenu(int facet, View anchor) {
        List<String> values = VoiceCatalog.values(voice.voices(), facet);
        Menu menu = new Menu(this).title(VoiceCatalog.FACETS[facet]);
        menu.pick("All", null, chosen[facet] == null, () -> {
            chosen[facet] = null;
            paint();
        });
        for (String value : values) {
            menu.pick(VoiceCatalog.label(facet, value), null, value.equals(chosen[facet]), () -> {
                chosen[facet] = value;
                paint();
            });
        }
        menu.show(anchor, false);
    }

    private List<String> all() {
        return voice.voices();
    }

    private String active(List<String> voices) {
        String chosenName = app.prefs.voiceName();
        return voices.isEmpty() || voices.contains(chosenName) ? chosenName : voices.get(0);
    }

    /** Draws the filters, the list and which voice is chosen and which is being said, when any of that changed. */
    private void paint() {
        if (chips == null) return;
        List<String> voices = all();
        String active = active(voices);
        String saying = voice.previewingVoice();
        List<String> shown = VoiceCatalog.filter(voices, query, chosen);
        String signature = voices + "|" + shown + "|" + active + "|" + query + "|" + java.util.Arrays.toString(chosen);
        if (!signature.equals(drawn)) {
            drawn = signature;
            for (int f = 0; f < chips.length; f++) {
                boolean on = chosen[f] != null;
                TextView words = (TextView) chips[f].getChildAt(0);
                words.setText(on ? VoiceCatalog.label(f, chosen[f]) : VoiceCatalog.FACETS[f]);
                words.setTextColor(Ui.color(this, on ? R.color.accent : R.color.text));
                ((ImageView) chips[f].getChildAt(1)).setColorFilter(Ui.color(this, on ? R.color.accent : R.color.muted));
                chips[f].setBackground(Ui.ripple(this, on
                        ? Ui.round(this, Ui.color(this, R.color.surface2), 20, Ui.color(this, R.color.accent))
                        : Ui.round(this, Ui.color(this, R.color.surface2), 20), 20));
                chips[f].setContentDescription(VoiceCatalog.FACETS[f] + ": " + (on ? VoiceCatalog.label(f, chosen[f]) : "all"));
            }
            list.removeAllViews();
            rows.clear();
            for (String name : shown) Rows.add(list, row(name));
            list.setVisibility(shown.isEmpty() ? View.GONE : View.VISIBLE);
            empty.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
            empty.setText(voices.isEmpty() ? "The voices are still being read from the voices file." : "No voice matches.");
        }
        for (Row row : rows) {
            boolean on = row.name.equals(active);
            row.check.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
            boolean playing = row.name.equals(saying);
            row.play.setImageResource(playing ? R.drawable.ic_stop : R.drawable.ic_play);
            row.play.setContentDescription(playing ? "Stop the sample of " + row.name : "Hear a sample of " + row.name);
        }
    }

    private LinearLayout row(String name) {
        LinearLayout row = Ui.row(this);
        row.setMinimumHeight(dp(64));
        row.setPadding(dp(6), dp(6), dp(16), dp(6));

        ImageView play = Ui.iconButton(this, R.drawable.ic_play, "Hear a sample of " + name);
        play.setColorFilter(Ui.color(this, R.color.text));
        play.setOnClickListener(v -> {
            if (name.equals(voice.previewingVoice())) voice.stopPreview();
            else voice.preview(name);
            paint();
        });
        row.addView(play, Ui.margins(Ui.lp(dp(48), dp(48)), 0, 0, dp(4), 0));

        LinearLayout words = Ui.column(this);
        TextView title = Ui.text(this, name, 16, R.color.text);
        Ui.medium(title);
        words.addView(title, Ui.lp(Ui.MATCH, Ui.WRAP));
        String sub = VoiceCatalog.subtitle(name);
        if (sub != null) words.addView(Ui.text(this, sub, 13.5f, R.color.muted), Rows.gap(this, 1));
        row.addView(words, Ui.margins(Ui.lp(0, Ui.WRAP, 1), 0, dp(4), 0, dp(4)));

        ImageView check = Ui.icon(this, R.drawable.ic_check, R.color.accent);
        check.setVisibility(View.INVISIBLE);
        row.addView(check, Ui.margins(Ui.lp(dp(22), dp(22)), dp(10), 0, 0, 0));

        row.setBackground(Ui.ripple(this, null, 0));
        Ui.tappable(row);
        row.setOnClickListener(v -> {
            app.prefs.setVoiceName(name);
            voice.preview(name); // a sample of it, said on the phone
            paint();
        });
        row.setAccessibilityDelegate(new Rows.State("android.widget.RadioButton", () -> name.equals(active(all()))));
        rows.add(new Row(name, play, check));
        return row;
    }
}
