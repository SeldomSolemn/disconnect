package com.seldomsolemn.disconnect;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;

import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * A WebSocket to the server (RFC 6455), as much of it as voice mode needs: Android has none of its own. One thread
 * opens it and then reads ({@link #read}); any thread may send. Nothing here may run on the main thread.
 */
final class WebSocket {
    /** What arrives, in order, on the thread that reads. */
    interface Listener {
        void text(String message);

        void binary(byte[] data);
    }

    /** The server answered, but with something other than a WebSocket. */
    static final class Refused extends IOException {
        final int status;

        Refused(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    /** The other side ended it in the regular way. */
    static final class Closed extends IOException {
        final int code;
        final String reason;

        Closed(int code, String reason) {
            super("closed " + code + (reason.isEmpty() ? "" : ": " + reason));
            this.code = code;
            this.reason = reason;
        }
    }

    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int TEXT = 1, BINARY = 2, CLOSE = 8, PING = 9, PONG = 10;
    private static final int LARGEST = 4 * 1024 * 1024, HEAD_MOST = 16 * 1024;
    /** After this long without a byte the server is asked for a sign of life; the third time in a row it is gone. */
    static final int QUIET_MS = 5000;
    private static final int QUIET_MOST = 3;

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private final SecureRandom random = new SecureRandom();
    private int quiet;

    private WebSocket(Socket socket) throws IOException {
        this.socket = socket;
        in = new BufferedInputStream(socket.getInputStream(), 16 * 1024);
        out = socket.getOutputStream();
    }

    /**
     * @param url  ws://host[:port]/path or wss://...
     * @param tls  for wss: the factory with the client certificate, or null for the phone's own
     */
    static WebSocket open(URI url, SSLSocketFactory tls, Map<String, String> headers, int timeoutMs) throws IOException {
        boolean secure = "wss".equals(url.getScheme());
        String host = url.getHost();
        int port = url.getPort() > 0 ? url.getPort() : secure ? 443 : 80;
        Socket socket = new Socket();
        try {
            socket.setTcpNoDelay(true); // 20 ms of sound at a time: none of it waits for the next
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            if (secure) {
                SSLSocketFactory factory = tls != null ? tls : (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket safe = (SSLSocket) factory.createSocket(socket, host, port, true);
                socket = safe;
                // a bare TLS socket checks who signed the certificate, but not whose it is unless told to
                SSLParameters parameters = safe.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                safe.setSSLParameters(parameters);
                safe.startHandshake();
            }
            WebSocket ws = new WebSocket(socket);
            String path = url.getRawPath() == null || url.getRawPath().isEmpty() ? "/" : url.getRawPath();
            if (url.getRawQuery() != null) path += "?" + url.getRawQuery();
            ws.shake(host + (url.getPort() > 0 ? ":" + url.getPort() : ""), path, headers);
            socket.setSoTimeout(QUIET_MS);
            return ws;
        } catch (IOException | RuntimeException e) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // it is not used any more
            }
            throw e;
        }
    }

    private void shake(String host, String path, Map<String, String> headers) throws IOException {
        byte[] nonce = new byte[16];
        random.nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        StringBuilder head = new StringBuilder("GET ").append(path).append(" HTTP/1.1\r\nHost: ").append(host)
                .append("\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: ").append(key).append("\r\n");
        for (Map.Entry<String, String> h : headers.entrySet()) head.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
        out.write(head.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();

        String[] lines = answer().split("\r\n");
        String[] first = lines[0].split(" ", 3);
        int status;
        try {
            status = Integer.parseInt(first[1]);
        } catch (RuntimeException e) {
            throw new Refused(0, "not an HTTP answer");
        }
        if (status != 101) throw new Refused(status, "HTTP " + status);
        String accept = null;
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().toLowerCase(Locale.ROOT).equals("sec-websocket-accept")) accept = line.substring(colon + 1).trim();
        }
        if (!accept(key).equals(accept)) throw new Refused(status, "not a WebSocket answer");
    }

    /** The answer's lines up to the empty one; what follows is already WebSocket. */
    private String answer() throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int end = 0;
        while (end < 4) {
            int b = in.read();
            if (b < 0) throw new EOFException("closed before it answered");
            head.write(b);
            end = b == (end % 2 == 0 ? '\r' : '\n') ? end + 1 : b == '\r' ? 1 : 0;
            if (head.size() > HEAD_MOST) throw new Refused(0, "the answer has no end");
        }
        return new String(head.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    static String accept(String key) throws IOException {
        try {
            byte[] sum = MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.ISO_8859_1));
            return Base64.getEncoder().encodeToString(sum);
        } catch (GeneralSecurityException e) {
            throw new IOException(e);
        }
    }

    // ---- reading -------------------------------------------------------------------------------------
    /** Hands on what arrives until the connection ends, and then says how: always with an exception. */
    void read(Listener listener) throws IOException {
        ByteArrayOutputStream parts = null; // of a message that comes in several frames
        int kind = 0;
        byte[] head = new byte[8];
        while (true) {
            fill(head, 2);
            boolean last = (head[0] & 0x80) != 0, masked = (head[1] & 0x80) != 0;
            int op = head[0] & 0x0F;
            long length = head[1] & 0x7F;
            if ((head[0] & 0x70) != 0 || masked) throw new IOException("a frame that was not agreed on");
            if (length >= 126) {
                int more = length == 126 ? 2 : 8;
                fill(head, more);
                length = 0;
                for (int i = 0; i < more; i++) length = length << 8 | head[i] & 0xFF;
            }
            if (length < 0 || length > LARGEST || parts != null && op < CLOSE && parts.size() + length > LARGEST) throw new IOException("a message that is too long");
            byte[] data = new byte[(int) length];
            fill(data, data.length);
            if (op == PING) {
                send(PONG, data, data.length);
            } else if (op == CLOSE) {
                int code = data.length >= 2 ? (data[0] & 0xFF) << 8 | data[1] & 0xFF : 1005;
                String reason = data.length > 2 ? new String(data, 2, data.length - 2, StandardCharsets.UTF_8) : "";
                try {
                    send(CLOSE, data, Math.min(2, data.length));
                } catch (IOException ignored) {
                    // it said goodbye and did not wait for an answer
                }
                throw new Closed(code, reason);
            } else if (op == TEXT || op == BINARY || op == 0) {
                if (op != 0) kind = op;
                if (!last || parts != null) {
                    if (parts == null) parts = new ByteArrayOutputStream();
                    parts.write(data, 0, data.length);
                    if (!last) continue;
                    data = parts.toByteArray();
                    parts = null;
                }
                if (kind == TEXT) listener.text(new String(data, StandardCharsets.UTF_8));
                else listener.binary(data);
            }
        }
    }

    /** Reads exactly n bytes. A pause of the server is no error, wherever in a frame it comes. */
    private void fill(byte[] into, int n) throws IOException {
        int at = 0;
        while (at < n) {
            int got;
            try {
                got = in.read(into, at, n - at);
            } catch (SocketTimeoutException e) {
                if (++quiet >= QUIET_MOST) throw e;
                send(PING, new byte[0], 0);
                continue;
            }
            if (got < 0) throw new EOFException("the connection ended");
            quiet = 0;
            at += got;
        }
    }

    // ---- sending -------------------------------------------------------------------------------------
    void send(String text) throws IOException {
        byte[] data = text.getBytes(StandardCharsets.UTF_8);
        send(TEXT, data, data.length);
    }

    void send(byte[] data) throws IOException {
        send(BINARY, data, data.length);
    }

    private void send(int op, byte[] data, int length) throws IOException {
        int extra = length < 126 ? 0 : length < 65536 ? 2 : 8;
        byte[] frame = new byte[2 + extra + 4 + length];
        frame[0] = (byte) (0x80 | op);
        frame[1] = (byte) (0x80 | (extra == 0 ? length : extra == 2 ? 126 : 127));
        for (int i = 0; i < extra; i++) frame[2 + i] = (byte) ((long) length >>> 8 * (extra - 1 - i));
        byte[] mask = new byte[4];
        synchronized (random) {
            random.nextBytes(mask);
        }
        int at = 2 + extra;
        System.arraycopy(mask, 0, frame, at, 4);
        for (int i = 0; i < length; i++) frame[at + 4 + i] = (byte) (data[i] ^ mask[i & 3]);
        synchronized (out) {
            out.write(frame);
            out.flush();
        }
    }

    /** Says goodbye and hangs up, without waiting for the answer. */
    void close() {
        try {
            socket.setSoLinger(true, 1);
            send(CLOSE, new byte[] {(byte) (1000 >>> 8), (byte) 1000}, 2);
        } catch (IOException | RuntimeException ignored) {
            // it was gone already
        }
        abort();
    }

    /** Hangs up at once; may be called from any thread, also while another one is sending. */
    void abort() {
        try {
            socket.close();
        } catch (IOException | RuntimeException ignored) {
            // it was gone already
        }
    }
}
