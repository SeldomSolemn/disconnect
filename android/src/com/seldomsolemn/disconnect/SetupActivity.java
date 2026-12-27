package com.seldomsolemn.disconnect;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.database.Cursor;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;

/** First run and "Connection": server address, password, optional client certificate. */
public final class SetupActivity extends Activity {
    private static final int PICK_CERT = 7;
    private App app;
    private EditText server, password;
    private TextView message, connect, wrongAddress, wrongPassword;
    private LinearLayout certificate;
    private android.widget.ProgressBar busy;
    private byte[] pendingCert;
    private String pendingCertName;

    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(base);
        android.content.res.Configuration look = Theme.override(base);
        if (look != null) applyOverrideConfiguration(look);
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        Theme.apply(this, true);
        app = (App) getApplication();
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout outer = Ui.column(this);
        outer.setGravity(Gravity.CENTER);
        LinearLayout box = Ui.column(this);
        int pad = Ui.dp(this, 24);
        box.setPadding(pad, pad, pad, pad);
        outer.addView(box, Ui.lp(Math.min(getResources().getDisplayMetrics().widthPixels, Ui.dp(this, 480)), Ui.WRAP));
        scroll.addView(outer);

        TextView title = Ui.heading(this, "Connect to your server");
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 26);
        box.addView(title);
        String note = getIntent().getStringExtra("note");
        TextView sub = Ui.text(this, note != null ? note : "Your chats and the desktop model live there.", 15, R.color.muted);
        box.addView(sub, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(this, 6), 0, Ui.dp(this, 14)));

        TextView addressLabel = Ui.label(this, "Server address");
        box.addView(addressLabel);
        server = Ui.field(this, "chat.example.com", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        server.setId(View.generateViewId());
        addressLabel.setLabelFor(server.getId());
        server.setSingleLine(true);
        server.setImeOptions(server.getImeOptions() | EditorInfo.IME_ACTION_NEXT);
        server.setText(app.prefs.server().replaceFirst("^https://", ""));
        box.addView(server, Ui.lp(Ui.MATCH, Ui.WRAP));
        wrongAddress = wrong(box);

        TextView passwordLabel = Ui.label(this, "Password");
        box.addView(passwordLabel);
        android.widget.FrameLayout hold = new android.widget.FrameLayout(this);
        password = Ui.field(this, "", HIDDEN);
        password.setId(View.generateViewId());
        passwordLabel.setLabelFor(password.getId());
        password.setPadding(password.getPaddingLeft(), password.getPaddingTop(), Ui.dp(this, 52), password.getPaddingBottom());
        password.setImeOptions(password.getImeOptions() | EditorInfo.IME_ACTION_GO);
        password.setOnEditorActionListener((v, action, event) -> {
            // a hardware Enter key reports both press and release: act on the press only
            if (event == null || event.getAction() == android.view.KeyEvent.ACTION_DOWN) connect();
            return true;
        });
        hold.addView(password, new android.widget.FrameLayout.LayoutParams(Ui.MATCH, Ui.WRAP));
        ImageView eye = Ui.quietIcon(this, R.drawable.ic_eye, "Show password");
        eye.setPadding(Ui.dp(this, 13), Ui.dp(this, 13), Ui.dp(this, 13), Ui.dp(this, 13));
        eye.setOnClickListener(v -> {
            boolean hidden = password.getInputType() == HIDDEN;
            int at = password.getSelectionEnd();
            password.setInputType(hidden ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD : HIDDEN);
            password.setSelection(Math.max(0, at));
            eye.setColorFilter(Ui.color(this, hidden ? R.color.accent : R.color.muted));
            eye.setContentDescription(hidden ? "Hide password" : "Show password");
        });
        hold.addView(eye, new android.widget.FrameLayout.LayoutParams(Ui.dp(this, 48), Ui.dp(this, 48), Gravity.END | Gravity.CENTER_VERTICAL));
        box.addView(hold, Ui.lp(Ui.MATCH, Ui.WRAP));
        wrongPassword = wrong(box);
        for (EditText field : new EditText[]{server, password}) {
            field.addTextChangedListener(new android.text.TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence t, int start, int count, int after) {}

                @Override
                public void onTextChanged(CharSequence t, int start, int before, int count) {}

                @Override
                public void afterTextChanged(android.text.Editable t) {
                    say(field == server ? wrongAddress : wrongPassword, null); // being put right
                }
            });
        }

        connect = Ui.button(this, "Connect", Ui.PRIMARY);
        connect.setOnClickListener(v -> connect());
        box.addView(connect, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(this, 24), 0, 0));
        // no server: the model on the phone, with a .gguf file imported from the phone's storage
        TextView offline = Ui.button(this, "Use offline (no server)", Ui.PLAIN);
        offline.setOnClickListener(v -> useOffline());
        box.addView(offline, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(this, 10), 0, 0));
        TextView offlineNote = Ui.text(this, "Runs a model on this phone. A server can be connected later in Settings.", 13, R.color.muted);
        offlineNote.setGravity(Gravity.CENTER);
        box.addView(offlineNote, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(this, 6), 0, 0));
        LinearLayout state = Ui.row(this);
        state.setMinimumHeight(Ui.dp(this, 44));
        busy = new android.widget.ProgressBar(this);
        busy.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Ui.color(this, R.color.accent)));
        busy.setVisibility(View.GONE);
        state.addView(busy, Ui.margins(Ui.lp(Ui.dp(this, 20), Ui.dp(this, 20)), 0, 0, Ui.dp(this, 10), 0));
        message = Ui.text(this, "", 14.5f, R.color.danger);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        state.addView(message, Ui.lp(0, Ui.WRAP, 1));
        box.addView(state, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(this, 6), 0, Ui.dp(this, 6)));
        certificate = Rows.card(this);
        box.addView(certificate, Ui.lp(Ui.MATCH, Ui.WRAP));
        setContentView(scroll);
        showCert();
    }

    private static final int HIDDEN = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;

    /** The line under a field that says what is wrong with it. */
    private TextView wrong(LinearLayout box) {
        TextView t = Ui.text(this, "", 14, R.color.danger);
        t.setPadding(Ui.dp(this, 4), Ui.dp(this, 6), 0, 0);
        t.setVisibility(View.GONE);
        t.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        box.addView(t);
        return t;
    }

    private static void say(TextView line, String text) {
        line.setText(text == null ? "" : text);
        line.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    private void showCert() {
        String name = pendingCertName != null ? pendingCertName : app.prefs.hasClientCert() ? app.prefs.clientCertName() : null;
        certificate.removeAllViews();
        LinearLayout row = Rows.add(certificate, Rows.action(this, R.drawable.ic_lock, name == null ? "Add a client certificate" : name,
                name == null ? "Only if your server asks for one" : "Client certificate. Tap to replace it", false, this::pickCertificate));
        if (name == null) return;
        ImageView remove = Ui.quietIcon(this, R.drawable.ic_delete, "Remove the certificate");
        remove.setOnClickListener(v -> Ask.confirm(this, "Remove the certificate?", "You need the .p12 file to add it again.", "Remove", true, () -> {
            pendingCert = null;
            pendingCertName = null;
            app.prefs.setClientCert(null, null, null);
            app.api.reloadCertificate();
            showCert();
        }));
        row.addView(remove);
    }

    private void pickCertificate() {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        pick.addCategory(Intent.CATEGORY_OPENABLE);
        pick.setType("*/*");
        pick.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/x-pkcs12", "application/octet-stream", "*/*"});
        startActivityForResult(pick, PICK_CERT);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_CERT || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while (in != null && (n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > 1024 * 1024) throw new java.io.IOException("too large");
            }
            String name = "certificate";
            try (Cursor cur = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cur != null && cur.moveToFirst()) name = cur.getString(0);
            }
            askCertPassword(out.toByteArray(), name);
        } catch (Exception e) {
            say(false, "That file could not be read. Try another .p12 file.");
        }
    }

    private void askCertPassword(byte[] p12, String name) {
        EditText pass = Ui.field(this, "Password of the file", HIDDEN);
        Ask.show(this, "Add certificate", name, pass, "Add", false, () -> {
            String secret = pass.getText().toString();
            try {
                Api.factoryFor(p12, secret);
            } catch (Exception e) {
                return "That password does not open the file.";
            }
            app.prefs.setClientCert(p12, secret, name);
            app.api.reloadCertificate();
            pendingCertName = name;
            say(false, "");
            showCert();
            return null;
        });
    }

    /** The line under the button: what is going on, or what went wrong. */
    private void say(boolean working, String text) {
        busy.setVisibility(working ? View.VISIBLE : View.GONE);
        message.setTextColor(Ui.color(this, working ? R.color.muted : R.color.danger));
        message.setText(text);
    }

    static String normalize(String typed) {
        String url = typed.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (url.isEmpty()) return "";
        if (!url.matches("(?i)^https?://.*")) url = "https://" + url;
        return url;
    }

    private void useOffline() {
        app.prefs.setOffline(true);
        app.phone.setTarget(true); // new messages go to the model on the phone
        startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
        finish();
    }

    private void connect() {
        if (!connect.isEnabled()) return; // one attempt at a time
        String url = normalize(server.getText().toString());
        String secret = password.getText().toString();
        say(false, "");
        say(wrongAddress, url.isEmpty() ? "Enter the server address." : null);
        say(wrongPassword, secret.isEmpty() ? "Enter the password." : null);
        if (url.isEmpty() || secret.isEmpty()) {
            (url.isEmpty() ? server : password).requestFocus();
            return;
        }
        if (url.toLowerCase().startsWith("http://") && !url.matches("(?i)^http://(127\\.0\\.0\\.1|localhost)(:\\d+)?$")) {
            say(wrongAddress, "Use an address that starts with https://");
            return;
        }
        if (!url.equals(app.prefs.server())) {
            app.prefs.setCookie(null); // a session is never sent to another address
            app.prefs.setServer(url);
        }
        Ui.enable(connect, false);
        say(true, "Connecting…");
        app.api.post("/api/login", Api.json("password", secret), ok -> {
            app.prefs.setOffline(false);
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
            finish();
        }, failure -> {
            Ui.enable(connect, true);
            say(false, failure.getMessage());
        });
    }
}
