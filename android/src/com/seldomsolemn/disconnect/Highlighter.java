package com.seldomsolemn.disconnect;

import android.content.Context;
import android.graphics.Typeface;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/** A small, forgiving code colourer: comments, strings, numbers, keywords, calls and type names. */
final class Highlighter {
    private static final Set<String> KEYWORDS = new HashSet<>(Arrays.asList((
            "abstract and as assert async await break case catch class const continue def default defer del do elif else "
            + "enum except export extends false False final finally fn for from func function global go if impl implements "
            + "import in interface is lambda let loop match mod module mut namespace new nil None not null of or override "
            + "package pass private protected pub public raise return select self static struct super switch then this throw "
            + "throws trait true True try type typeof undefined unless until use using val var virtual void when where while "
            + "with yield echo fi done esac elif local then function exit "
            + "SELECT FROM WHERE INSERT INTO VALUES UPDATE SET DELETE CREATE TABLE ALTER DROP JOIN LEFT RIGHT INNER OUTER ON "
            + "GROUP BY ORDER HAVING LIMIT AS AND OR NOT NULL IS IN DISTINCT UNION INDEX PRIMARY KEY").split(" ")));
    private static final Set<String> HASH = set("python py bash sh shell zsh fish yaml yml toml ruby rb r perl pl makefile make dockerfile ini conf nix powershell ps1 elixir");
    private static final Set<String> DASH = set("sql lua haskell hs ada");
    private static final Set<String> NONE = set("text plain plaintext txt output console log diff markdown md");

    private Highlighter() {}

    private static Set<String> set(String words) {
        return new HashSet<>(Arrays.asList(words.split(" ")));
    }

    static CharSequence highlight(Context c, String code, String lang) {
        if (lang.isEmpty() || NONE.contains(lang) || code.length() > 60000) return code;
        final int key = Ui.color(c, R.color.hl_key), str = Ui.color(c, R.color.hl_str), com = Ui.color(c, R.color.hl_com),
                num = Ui.color(c, R.color.hl_num), fn = Ui.color(c, R.color.hl_fn), type = Ui.color(c, R.color.hl_type);
        boolean hash = HASH.contains(lang), dash = DASH.contains(lang);
        boolean slash = !hash && !dash;
        boolean python = lang.equals("python") || lang.equals("py");
        boolean markup = lang.equals("html") || lang.equals("xml") || lang.equals("svg");
        SpannableString out = new SpannableString(code);
        int n = code.length(), i = 0;
        while (i < n) {
            char ch = code.charAt(i);
            // comments
            if (hash && ch == '#' || dash && ch == '-' && i + 1 < n && code.charAt(i + 1) == '-'
                    || slash && !markup && ch == '/' && i + 1 < n && code.charAt(i + 1) == '/') {
                int end = code.indexOf('\n', i);
                if (end < 0) end = n;
                span(out, i, end, com, true);
                i = end;
                continue;
            }
            if (slash && !markup && ch == '/' && i + 1 < n && code.charAt(i + 1) == '*') {
                int end = code.indexOf("*/", i + 2);
                end = end < 0 ? n : end + 2;
                span(out, i, end, com, true);
                i = end;
                continue;
            }
            if (markup && code.startsWith("<!--", i)) {
                int end = code.indexOf("-->", i + 4);
                end = end < 0 ? n : end + 3;
                span(out, i, end, com, true);
                i = end;
                continue;
            }
            // strings
            if (ch == '"' || ch == '\'' || ch == '`') {
                int end;
                if (python && code.startsWith(String.valueOf(ch) + ch + ch, i)) {
                    end = code.indexOf(String.valueOf(ch) + ch + ch, i + 3);
                    end = end < 0 ? n : end + 3;
                } else {
                    end = i + 1;
                    while (end < n && code.charAt(end) != ch && (ch == '`' || code.charAt(end) != '\n')) {
                        if (code.charAt(end) == '\\') end++;
                        end++;
                    }
                    end = Math.min(n, end + 1);
                    // an apostrophe in prose or a Rust lifetime is not a string
                    if (ch == '\'' && (end >= n || code.charAt(end - 1) != '\'')) {
                        i++;
                        continue;
                    }
                }
                span(out, i, end, str, false);
                i = end;
                continue;
            }
            // numbers
            if (Character.isDigit(ch) && (i == 0 || !Character.isLetterOrDigit(code.charAt(i - 1)) && code.charAt(i - 1) != '_')) {
                int end = i + 1;
                while (end < n && (Character.isLetterOrDigit(code.charAt(end)) || code.charAt(end) == '.' || code.charAt(end) == '_')) end++;
                span(out, i, end, num, false);
                i = end;
                continue;
            }
            // words
            if (Character.isLetter(ch) || ch == '_') {
                int end = i + 1;
                while (end < n && (Character.isLetterOrDigit(code.charAt(end)) || code.charAt(end) == '_')) end++;
                String word = code.substring(i, end);
                if (markup) {
                    if (i > 0 && (code.charAt(i - 1) == '<' || code.charAt(i - 1) == '/')) span(out, i, end, type, false);
                } else if (KEYWORDS.contains(word)) {
                    span(out, i, end, key, false);
                } else if (end < n && code.charAt(end) == '(') {
                    span(out, i, end, fn, false);
                } else if (Character.isUpperCase(ch) && word.length() > 1 && !word.equals(word.toUpperCase())) {
                    span(out, i, end, type, false);
                }
                i = end;
                continue;
            }
            i++;
        }
        return out;
    }

    private static void span(SpannableString s, int start, int end, int color, boolean italic) {
        s.setSpan(new ForegroundColorSpan(color), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (italic) s.setSpan(new StyleSpan(Typeface.ITALIC), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
    }
}
