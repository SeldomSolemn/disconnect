package com.seldomsolemn.disconnect;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.provider.OpenableColumns;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** A text file waiting to go along with the next message. */
final class Attach {
    static final int MAX_FILES = 20;
    static final int MAX_FILE_BYTES = 1_000_000;
    static final int MAX_TOTAL_CHARS = 1_500_000;
    /** A rough guess, only for showing how much of the context a file takes. */
    static final double CHARS_PER_TOKEN = 3.0;

    final String name, text;

    Attach(String name, String text) {
        this.name = name;
        this.text = text;
    }

    long tokens() {
        return Math.round(text.length() / CHARS_PER_TOKEN);
    }

    static long tokens(List<Attach> files) {
        long sum = 0;
        for (Attach f : files) sum += f.tokens();
        return sum;
    }

    static JSONArray json(List<Attach> files) {
        JSONArray out = new JSONArray();
        try {
            for (Attach f : files) out.put(new JSONObject().put("name", f.name).put("text", f.text));
        } catch (JSONException ignored) {
            // keys are constants
        }
        return out;
    }

    /** Thrown with a sentence that can be shown as it is. */
    static final class Refused extends Exception {
        Refused(String message) {
            super(message);
        }
    }

    /** Reads a file the user picked or shared. Call off the main thread. */
    static Attach read(Context c, Uri uri) throws Refused {
        String name = name(c, uri);
        byte[] data;
        try (InputStream in = c.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IOException("no stream");
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > MAX_FILE_BYTES) throw new Refused(name + " is larger than 1 MB.");
            }
            data = out.toByteArray();
        } catch (IOException | SecurityException e) {
            throw new Refused(name + " could not be read.");
        }
        int start = data.length >= 3 && (data[0] & 0xFF) == 0xEF && (data[1] & 0xFF) == 0xBB && (data[2] & 0xFF) == 0xBF ? 3 : 0;
        for (int i = start; i < data.length; i++) {
            if (data[i] == 0) throw new Refused(name + " is not a text file.");
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(data, start, data.length - start)).toString();
        } catch (CharacterCodingException e) {
            throw new Refused(name + " is not a text file.");
        }
        if (text.trim().isEmpty()) throw new Refused(name + " is empty.");
        return new Attach(name, text.replace("\r\n", "\n"));
    }

    private static String name(Context c, Uri uri) {
        String name = null;
        try (Cursor cursor = c.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0);
        } catch (RuntimeException ignored) {
            // some apps share files without a name
        }
        if (name == null || name.trim().isEmpty()) name = uri.getLastPathSegment();
        if (name == null || name.trim().isEmpty()) name = "file";
        int slash = name.lastIndexOf('/');
        return slash >= 0 && slash < name.length() - 1 ? name.substring(slash + 1) : name;
    }
}
