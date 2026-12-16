package local.qwenchat;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.database.Cursor;
import android.text.InputType;
import android.view.Gravity;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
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
    private TextView certLine, certButton, remove, message, connect;
    private byte[] pendingCert;
    private String pendingCertName;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        app = (App) getApplication();
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout box = Ui.column(this);
        box.setGravity(Gravity.CENTER_VERTICAL);
        int pad = Ui.dp(this, 26);
        box.setPadding(pad, pad, pad, pad);
        scroll.addView(box);

        TextView title = Ui.text(this, "Connect", 24, R.color.text);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        box.addView(title);
        String note = getIntent().getStringExtra("note");
        TextView sub = Ui.text(this, note != null ? note : "Enter the address of your chat server and its password.", 14.5f, R.color.muted);
        box.addView(sub, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(this, 6), 0, Ui.dp(this, 18)));

        box.addView(label("Server address"));
        server = field("chat.example.com", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        server.setText(app.prefs.server().replaceFirst("^https://", ""));
        box.addView(server, fieldParams());

        box.addView(label("Password"));
        password = field("", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        password.setImeOptions(password.getImeOptions() | EditorInfo.IME_ACTION_GO);
        password.setOnEditorActionListener((v, action, event) -> {
            // a hardware Enter key reports both press and release: act on the press only
            if (event == null || event.getAction() == android.view.KeyEvent.ACTION_DOWN) connect();
            return true;
        });
        box.addView(password, fieldParams());

        box.addView(label("Client certificate (only if your server asks for one)"));
        certLine = Ui.text(this, "", 14.5f, R.color.text);
        box.addView(certLine, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(this, 4), 0, Ui.dp(this, 8)));
        LinearLayout certRow = Ui.row(this);
        certButton = Ui.button(this, "Choose a .p12 file", Ui.PLAIN);
        certButton.setOnClickListener(v -> pickCertificate());
        certRow.addView(certButton);
        remove = Ui.action(this, "Remove");
        remove.setOnClickListener(v -> {
            pendingCert = null;
            pendingCertName = null;
            app.prefs.setClientCert(null, null, null);
            app.api.reloadCertificate();
            showCert();
        });
        certRow.addView(remove, Ui.margins(Ui.lp(Ui.WRAP, Ui.WRAP), Ui.dp(this, 8), 0, 0, 0));
        box.addView(certRow);

        connect = Ui.button(this, "Connect", Ui.PRIMARY);
        connect.setOnClickListener(v -> connect());
        box.addView(connect, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(this, 22), 0, 0));
        message = Ui.text(this, "", 14.5f, R.color.danger);
        box.addView(message, Ui.margins(Ui.lp(Ui.MATCH, Ui.WRAP), 0, Ui.dp(this, 12), 0, 0));
        setContentView(scroll);
        showCert();
    }

    private TextView label(String text) {
        return Ui.label(this, text);
    }

    private EditText field(String hint, int inputType) {
        EditText e = Ui.field(this, hint, inputType);
        return e;
    }

    private LinearLayout.LayoutParams fieldParams() {
        return Ui.lp(Ui.MATCH, Ui.WRAP);
    }

    private void showCert() {
        String name = pendingCertName != null ? pendingCertName : app.prefs.hasClientCert() ? app.prefs.clientCertName() : null;
        certLine.setText(name == null ? "None" : "Installed: " + name);
        certButton.setText(name == null ? "Choose a .p12 file" : "Replace");
        remove.setVisibility(name == null ? android.view.View.GONE : android.view.View.VISIBLE);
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
            message.setText("Could not read that file.");
        }
    }

    private void askCertPassword(byte[] p12, String name) {
        EditText pass = field("Password of the file", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        LinearLayout wrap = Ui.column(this);
        int pad = Ui.dp(this, 22);
        wrap.setPadding(pad, Ui.dp(this, 8), pad, 0);
        wrap.addView(pass);
        new android.app.AlertDialog.Builder(this)
                .setTitle(name)
                .setView(wrap)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Add", (d, w) -> {
                    String secret = pass.getText().toString();
                    try {
                        Api.factoryFor(p12, secret);
                        app.prefs.setClientCert(p12, secret, name);
                        app.api.reloadCertificate();
                        pendingCertName = name;
                        message.setText("");
                        showCert();
                    } catch (Exception e) {
                        message.setText("That file could not be opened with this password.");
                    }
                })
                .show();
    }

    static String normalize(String typed) {
        String url = typed.trim();
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        if (url.isEmpty()) return "";
        if (!url.matches("(?i)^https?://.*")) url = "https://" + url;
        return url;
    }

    private void connect() {
        if (!connect.isEnabled()) return; // one attempt at a time
        String url = normalize(server.getText().toString());
        String secret = password.getText().toString();
        if (url.isEmpty() || secret.isEmpty()) {
            message.setText("Enter the address and the password.");
            return;
        }
        if (url.toLowerCase().startsWith("http://") && !url.matches("(?i)^http://(127\\.0\\.0\\.1|localhost)(:\\d+)?$")) {
            message.setText("Only https addresses are allowed.");
            return;
        }
        if (!url.equals(app.prefs.server())) {
            app.prefs.setCookie(null); // a session is never sent to another address
            app.prefs.setServer(url);
        }
        connect.setEnabled(false);
        connect.setAlpha(0.5f);
        message.setTextColor(Ui.color(this, R.color.muted));
        message.setText("Connecting…");
        app.api.post("/api/login", Api.json("password", secret), ok -> {
            startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
            finish();
        }, failure -> {
            connect.setEnabled(true);
            connect.setAlpha(1f);
            message.setTextColor(Ui.color(this, R.color.danger));
            message.setText(failure.getMessage());
        });
    }
}
