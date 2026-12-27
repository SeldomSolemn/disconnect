package com.seldomsolemn.disconnect;

import android.os.Handler;
import android.os.Looper;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSocketFactory;

/** Talks to the gateway. Every call runs off the main thread; results come back on it. */
final class Api {
    static final class Failure extends Exception {
        final int status; // 0 = could not reach the server
        final JSONObject data;

        Failure(int status, String message, JSONObject data) {
            super(message);
            this.status = status;
            this.data = data == null ? new JSONObject() : data;
        }
    }

    interface Ok { void run(JSONObject result); }
    interface Err { void run(Failure failure); }
    interface Events {
        /** Called on the main thread. Return true when the stream is over. */
        boolean onEvent(JSONObject event);
    }

    private final Prefs prefs;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Run on the main thread when the server says the session is no longer valid. */
    volatile Runnable signedOut;
    private volatile SSLSocketFactory clientCertFactory;
    private volatile boolean factoryLoaded;

    Api(Prefs prefs) {
        this.prefs = prefs;
    }

    /** Call after the client certificate was changed. */
    void reloadCertificate() {
        factoryLoaded = false;
        clientCertFactory = null;
    }

    static SSLSocketFactory factoryFor(byte[] p12, String password) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(new ByteArrayInputStream(p12), password.toCharArray());
        if (!store.aliases().hasMoreElements()) throw new IOException("The file holds no certificate.");
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, password.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        return context.getSocketFactory();
    }

    /** With the client certificate, or null when there is none. */
    SSLSocketFactory factory() {
        if (!factoryLoaded) {
            synchronized (this) {
                if (!factoryLoaded) {
                    byte[] p12 = prefs.clientCert();
                    if (p12 != null) {
                        try {
                            clientCertFactory = factoryFor(p12, prefs.clientCertPassword());
                        } catch (Exception e) {
                            clientCertFactory = null;
                        }
                    }
                    factoryLoaded = true;
                }
            }
        }
        return clientCertFactory;
    }

    /** Whether a server address is set. Without one, nothing is sent anywhere. */
    boolean hasServer() {
        return !prefs.server().isEmpty();
    }

    private HttpURLConnection open(String method, String path, int readTimeoutMs) throws IOException {
        if (!hasServer()) throw new IOException("No server is set.");
        HttpURLConnection c = (HttpURLConnection) new URL(prefs.server() + path).openConnection();
        SSLSocketFactory f = factory();
        if (f != null && c instanceof HttpsURLConnection) ((HttpsURLConnection) c).setSSLSocketFactory(f);
        c.setRequestMethod(method);
        c.setConnectTimeout(12000);
        c.setReadTimeout(readTimeoutMs);
        c.setInstanceFollowRedirects(false);
        c.setUseCaches(false);
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent", "qwen-chat-android/" + Version.NAME);
        String cookie = prefs.cookie();
        if (cookie != null) c.setRequestProperty("Cookie", cookie);
        return c;
    }

    /**
     * A connection for something large or long: a model file, the answer to a question. {@code pathOrUrl}: a path
     * on the gateway, which gets the session and the client certificate, or an https address elsewhere (a model
     * file on a public host), which gets neither.
     */
    HttpURLConnection connect(String method, String pathOrUrl, int readTimeoutMs) throws IOException {
        if (pathOrUrl.startsWith("/")) return open(method, pathOrUrl, readTimeoutMs);
        URL url = new URL(pathOrUrl);
        if (!"https".equals(url.getProtocol())) throw new IOException("Only https addresses are allowed (CLEARTEXT).");
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(12000);
        c.setReadTimeout(readTimeoutMs);
        c.setUseCaches(false);
        c.setRequestProperty("User-Agent", "qwen-chat-android/" + Version.NAME);
        return c;
    }

    /**
     * Asks the model that runs on the server one question (POST /api/ask) and waits for the whole answer: the
     * last event, {"status", "content", "error", "model", "stats"}. Blocking, for a worker thread. {@code progress}
     * gets the events before it, on that thread. {@code holder} is given the connection, so that another thread
     * can end the wait by disconnecting it; {@code cancel} says that this was the reason.
     */
    static final int ASK_CONNECT_MS = 15_000, ASK_READ_MS = 90_000;

    JSONObject ask(String prompt, Events progress, AtomicReference<HttpURLConnection> holder, AtomicBoolean cancel) throws Failure {
        HttpURLConnection c = null;
        try {
            // The server sends a keep-alive every few seconds while its model works, so a minute and a half
            // without a byte means it is gone; and it gets a little longer than other calls to be found at all.
            c = open("POST", "/api/ask", ASK_READ_MS);
            c.setConnectTimeout(ASK_CONNECT_MS);
            holder.set(c);
            byte[] data = json("prompt", prompt).toString().getBytes(StandardCharsets.UTF_8);
            c.setRequestProperty("X-QC", "1");
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "text/event-stream");
            c.setRequestProperty("Accept-Encoding", "identity");
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(data.length);
            try (OutputStream out = c.getOutputStream()) {
                out.write(data);
            }
            int status = c.getResponseCode();
            if (status != 200) {
                String text = readAll(c.getErrorStream());
                String message = "The server answered with an error (" + status + ").";
                try {
                    message = new JSONObject(text).optString("error", message);
                } catch (JSONException ignored) {
                    // not the gateway's own error: the status says enough
                }
                throw new Failure(status, status == 404 ? "The server is too old to be asked by the phone's model." : message, null);
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                if (cancel.get()) break;
                if (!line.startsWith("data:")) continue;
                JSONObject event = new JSONObject(line.substring(5).trim());
                if ("end".equals(event.optString("t"))) return event;
                if (progress != null) progress.onEvent(event);
            }
            throw new Failure(0, cancel.get() ? "Stopped." : "The connection to the server was lost before the answer was complete.", null);
        } catch (JSONException e) {
            throw new Failure(0, "The server's answer could not be read.", null);
        } catch (SocketTimeoutException e) {
            if (cancel.get()) throw new Failure(0, "Stopped.", null);
            // which of the two waits ran out: before the server was reached, or while it was to answer
            boolean reached = c != null && !String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).contains("connect");
            throw new Failure(0, reached ? "The desktop server sent nothing for " + ASK_READ_MS / 1000 + " seconds."
                    : "The desktop server could not be reached within " + ASK_CONNECT_MS / 1000 + " seconds.", null);
        } catch (IOException e) {
            if (cancel.get()) throw new Failure(0, "Stopped.", null);
            throw unreachable(e);
        } finally {
            holder.set(null);
            if (c != null) c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Says in plain words why the server could not be reached. */
    static Failure unreachable(IOException e) {
        if ("No server is set.".equals(e.getMessage())) return new Failure(0, "No server is set.", null);
        String detail = (e.getMessage() + " " + e.getCause()).toUpperCase(Locale.ROOT);
        String text;
        if (e instanceof UnknownHostException) {
            text = "That address was not found. Check the spelling and your connection.";
        } else if (e instanceof SocketTimeoutException) {
            text = "The server did not answer in time.";
        } else if (detail.contains("CERTIFICATE_REQUIRED") || detail.contains("BAD_CERTIFICATE")
                || detail.contains("CERTIFICATE_UNKNOWN") || detail.contains("HANDSHAKE_FAILURE")) {
            text = "The server asks for a client certificate, and this phone's is missing or was not accepted.";
        } else if (e instanceof SSLPeerUnverifiedException || detail.contains("HOSTNAME")) {
            text = "The server's certificate is for a different address.";
        } else if (detail.contains("TRUST ANCHOR") || detail.contains("CERTPATH")) {
            text = "The server's certificate is not trusted by this phone.";
        } else if (e instanceof SSLException) {
            text = "The secure connection failed.";
        } else if (detail.contains("CLEARTEXT")) {
            text = "Only https addresses are allowed.";
        } else {
            text = "Could not reach the server.";
        }
        return new Failure(0, text, null);
    }

    /** Blocking call; use {@link #call} from the UI. */
    JSONObject request(String method, String path, JSONObject body) throws Failure {
        HttpURLConnection c = null;
        try {
            c = open(method, path, 30000);
            if ("DELETE".equals(method)) {
                c.setRequestProperty("X-QC", "1");
            } else if (!"GET".equals(method)) {
                byte[] data = (body == null ? new JSONObject() : body).toString().getBytes(StandardCharsets.UTF_8);
                c.setRequestProperty("X-QC", "1");
                c.setRequestProperty("Content-Type", "application/json");
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(data.length);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(data);
                }
            }
            int status = c.getResponseCode();
            String text = readAll(status >= 400 ? c.getErrorStream() : c.getInputStream());
            JSONObject json;
            try {
                json = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            } catch (JSONException e) {
                throw new Failure(status, status >= 400 ? "The server answered with an error (" + status + ")."
                        : "That address did not answer like the chat server.", null);
            }
            if (status >= 400) {
                throw new Failure(status, json.optString("error", "That did not work (" + status + ")."), json);
            }
            if ("/api/login".equals(path)) rememberSession(c);
            return json;
        } catch (IOException e) {
            throw unreachable(e);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void rememberSession(HttpURLConnection c) {
        for (Map.Entry<String, List<String>> header : c.getHeaderFields().entrySet()) {
            if (header.getKey() == null || !header.getKey().equalsIgnoreCase("Set-Cookie")) continue;
            for (String value : header.getValue()) {
                String pair = value.split(";", 2)[0].trim();
                if (pair.startsWith("__Host-qc_session=") || pair.startsWith("qc_session=")) prefs.setCookie(pair);
            }
        }
    }

    void call(String method, String path, JSONObject body, Ok ok, Err err) {
        pool.execute(() -> {
            try {
                JSONObject result = request(method, path, body);
                main.post(() -> ok.run(result));
            } catch (Failure failure) {
                Runnable hook = signedOut;
                if (failure.status == 401 && hook != null && !"/api/login".equals(path)) {
                    main.post(hook);
                    return;
                }
                main.post(() -> { if (err != null) err.run(failure); });
            }
        });
    }

    void get(String path, Ok ok, Err err) { call("GET", path, null, ok, err); }

    void post(String path, JSONObject body, Ok ok, Err err) { call("POST", path, body, ok, err); }

    /**
     * Follows the reply being written in a chat, starting after event number {@code after}.
     * Reconnects by itself until the stream ends or {@code cancel} is set. The returned flag stops it.
     */
    AtomicBoolean follow(String chatId, int after, Events listener, Runnable onSignedOut) {
        AtomicBoolean cancel = new AtomicBoolean(false);
        pool.execute(() -> {
            int[] seq = {after};
            long pause = 400;
            while (!cancel.get()) {
                HttpURLConnection c = null;
                try {
                    c = open("GET", "/api/chats/" + chatId + "/events?after=" + seq[0], 40000);
                    c.setRequestProperty("Accept", "text/event-stream");
                    c.setRequestProperty("Accept-Encoding", "identity");
                    int status = c.getResponseCode();
                    if (status == 401) {
                        main.post(onSignedOut);
                        return;
                    }
                    if (status != 200) throw new IOException("status " + status);
                    BufferedReader reader = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    int id = -1;
                    while (!cancel.get() && (line = reader.readLine()) != null) {
                        if (line.startsWith("id: ")) {
                            id = Integer.parseInt(line.substring(4).trim());
                        } else if (line.startsWith("data: ")) {
                            JSONObject event = new JSONObject(line.substring(6));
                            if (id >= 0) seq[0] = id;
                            pause = 400;
                            String type = event.optString("t");
                            boolean last = "end".equals(type) || "idle".equals(type);
                            main.post(() -> { if (!cancel.get() && listener.onEvent(event)) cancel.set(true); });
                            if (last) return;
                        }
                    }
                } catch (IOException | JSONException | NumberFormatException e) {
                    // dropped connection: try again from the last event we saw
                } finally {
                    if (c != null) c.disconnect();
                }
                if (cancel.get()) return;
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException e) {
                    return;
                }
                pause = Math.min(pause * 2, 5000);
            }
        });
        return cancel;
    }

    /** A text value that may be missing or null in the JSON. */
    static String str(JSONObject o, String key) {
        return o == null || o.isNull(key) ? null : o.optString(key);
    }

    static JSONObject json(Object... pairs) {
        JSONObject o = new JSONObject();
        try {
            for (int i = 0; i + 1 < pairs.length; i += 2) {
                o.put((String) pairs[i], pairs[i + 1] == null ? JSONObject.NULL : pairs[i + 1]);
            }
        } catch (JSONException ignored) {
            // keys are constants
        }
        return o;
    }
}
