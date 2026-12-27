package com.seldomsolemn.disconnect;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * What the app remembers. The session and the client certificate are encrypted with a key that
 * lives in the phone's hardware-backed keystore and never leaves it.
 */
final class Prefs {
    private static final String KEY_ALIAS = "qwenchat.storage.v1";
    private final SharedPreferences sp;

    Prefs(Context c) {
        sp = c.getSharedPreferences("app", Context.MODE_PRIVATE);
    }

    String server() {
        return sp.getString("server", "");
    }

    void setServer(String url) {
        sp.edit().putString("server", url).apply();
    }

    /**
     * Whether "Use offline" was chosen on the first screen: the app then opens without a server and without
     * signing in, and stays that way until a server is signed in to.
     */
    boolean offline() {
        return sp.getBoolean("offline", false);
    }

    void setOffline(boolean on) {
        sp.edit().putBoolean("offline", on).apply();
    }

    String cookie() {
        return decrypt(sp.getString("session", null));
    }

    void setCookie(String cookie) {
        sp.edit().putString("session", cookie == null ? null : encrypt(cookie.getBytes(StandardCharsets.UTF_8))).apply();
    }

    boolean hasClientCert() {
        return sp.contains("cert");
    }

    byte[] clientCert() {
        String raw = sp.getString("cert", null);
        byte[] plain = raw == null ? null : decryptBytes(raw);
        return plain;
    }

    String clientCertPassword() {
        String v = decrypt(sp.getString("cert_pass", null));
        return v == null ? "" : v;
    }

    String clientCertName() {
        return sp.getString("cert_name", "");
    }

    void setClientCert(byte[] p12, String password, String name) {
        SharedPreferences.Editor e = sp.edit();
        if (p12 == null) {
            e.remove("cert").remove("cert_pass").remove("cert_name");
        } else {
            e.putString("cert", encrypt(p12));
            e.putString("cert_pass", encrypt(password.getBytes(StandardCharsets.UTF_8)));
            e.putString("cert_name", name);
        }
        e.apply();
    }

    String effort() {
        return sp.getString("effort", "");
    }

    void setEffort(String value) {
        sp.edit().putString("effort", value).apply();
    }

    /** The thinking level of chats started from the assistant panel; the app's own level until one is chosen there. */
    String assistEffort() {
        return sp.getString("assist.effort", effort());
    }

    void setAssistEffort(String value) {
        sp.edit().putString("assist.effort", value).apply();
    }

    /** Show a notification when a reply finishes while the app is off the screen. */
    boolean notifyReplies() {
        return sp.getBoolean("notify", true);
    }

    void setNotifyReplies(boolean on) {
        sp.edit().putBoolean("notify", on).apply();
    }

    /** Tapping beside the assistant panel keeps the chat as a bubble (needs "Display over other apps"). */
    boolean bubble() {
        return sp.getBoolean("bubble", false);
    }

    void setBubble(boolean on) {
        sp.edit().putBoolean("bubble", on).apply();
    }

    /** Where the bubble was left: on the right edge or the left, and how far down the screen (0 to 1). */
    boolean bubbleRight() {
        return sp.getBoolean("bubble.right", true);
    }

    float bubbleDown() {
        return sp.getFloat("bubble.down", 0.6f);
    }

    void setBubblePlace(boolean right, float down) {
        sp.edit().putBoolean("bubble.right", right).putFloat("bubble.down", down).apply();
    }

    /** The microphone in the message box: talk to the model, and hear its answer (Voice). */
    boolean voiceButton() {
        return sp.getBoolean("voice.button", true);
    }

    void setVoiceButton(boolean on) {
        sp.edit().putBoolean("voice.button", on).apply();
    }

    /** After an answer has been read aloud the microphone opens again by itself. */
    boolean handsFree() {
        return sp.getBoolean("voice.handsfree", false);
    }

    void setHandsFree(boolean on) {
        sp.edit().putBoolean("voice.handsfree", on).apply();
    }

    /** The voice that reads; one that the voices file does not have is replaced by the file's first. */
    String voiceName() {
        return sp.getString("voice.name", "Tilly");
    }

    void setVoiceName(String name) {
        sp.edit().putString("voice.name", name).apply();
    }

    boolean notifyAsked() {
        return sp.getBoolean("notify.asked", false);
    }

    void setNotifyAsked() {
        sp.edit().putBoolean("notify.asked", true).apply();
    }

    String draft(String chatId) {
        return sp.getString("draft." + (chatId == null ? "new" : chatId), "");
    }

    void setDraft(String chatId, String text) {
        String key = "draft." + (chatId == null ? "new" : chatId);
        if (text == null || text.isEmpty()) sp.edit().remove(key).apply();
        else sp.edit().putString(key, text).apply();
    }

    // ---- encryption -----------------------------------------------------------------------
    private SecretKey key() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        KeyGenerator gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        gen.init(new KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return gen.generateKey();
    }

    private String encrypt(byte[] plain) {
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key());
            byte[] iv = cipher.getIV();
            byte[] body = cipher.doFinal(plain);
            byte[] out = new byte[1 + iv.length + body.length];
            out[0] = (byte) iv.length;
            System.arraycopy(iv, 0, out, 1, iv.length);
            System.arraycopy(body, 0, out, 1 + iv.length, body.length);
            return Base64.encodeToString(out, Base64.NO_WRAP);
        } catch (Exception e) {
            throw new IllegalStateException("The phone's keystore is not usable: " + e.getMessage(), e);
        }
    }

    private byte[] decryptBytes(String stored) {
        try {
            byte[] raw = Base64.decode(stored, Base64.NO_WRAP);
            int ivLength = raw[0];
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key(), new GCMParameterSpec(128, raw, 1, ivLength));
            return cipher.doFinal(raw, 1 + ivLength, raw.length - 1 - ivLength);
        } catch (Exception e) {
            return null; // treated as "not set": the app asks to sign in again
        }
    }

    private String decrypt(String stored) {
        if (stored == null) return null;
        byte[] plain = decryptBytes(stored);
        return plain == null ? null : new String(plain, StandardCharsets.UTF_8);
    }
}
