package com.seldomsolemn.disconnect;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * An answer put into words that can be said, piece by piece while it is still being written.
 *
 * What is on the screen is Markdown, and the voice (Phonon, see LocalVoice) says text exactly as it is given:
 * it reads digits below a thousand and years by itself, and nothing else that is not a word. So here the markup
 * goes, a block of code becomes one short sentence (the code is on the screen), and larger numbers, money, measures
 * and signs are written out the way the makers of the voice write them for it ("1 thousand 234", "3 point 14",
 * "4 dollars and 59 cents"). A time stays as it is written, "3:45 PM": that is how this voice reads it right, while
 * it says "3-45" as "three to forty-five". Each of these forms was spoken by the voice and heard back as meant.
 *
 * Nothing here knows about Android: tests/SpeakableTest.java runs on any computer.
 */
final class Speakable {
    static final String CODE_CUE = "The code is on screen.";
    static final String MATH_CUE = "The formula is on screen.";

    /** A piece is closed once it has this many characters: long enough to sound connected, short enough to start soon. */
    private static final int PIECE_CHARS = 180;
    /** A sentence without an end in sight is cut at a comma after this many characters, and anywhere after twice as many. */
    private static final int LONG_SENTENCE = 260;

    private Speakable() {}

    /** A part of the answer that is ready to be said. */
    static final class Piece {
        /** The words; empty when that part of the answer holds nothing to say (markup only). */
        final String say;
        /** Where in the answer the next piece starts. */
        final int next;

        Piece(String say, int next) {
            this.say = say;
            this.next = next;
        }
    }

    /**
     * The next piece of {@code answer} from {@code from} on: whole sentences only, since a voice that is given
     * half of one cannot know how it ends. {@code done}: nothing will be added to the answer any more, so what is
     * left counts as a sentence. Returns null when there is nothing to say yet, or nothing left.
     */
    static Piece next(String answer, int from, boolean done) {
        final int n = answer.length();
        StringBuilder say = new StringBuilder();
        int at = Math.max(0, Math.min(from, n));
        while (at < n && say.length() < PIECE_CHARS) {
            int start = at;
            while (start < n && Character.isWhitespace(answer.charAt(start))) start++;
            if (start >= n) {
                if (done) at = n;
                break;
            }
            if (lineStart(answer, start) && (answer.startsWith("```", start) || answer.startsWith("~~~", start))) {
                int end = fenceEnd(answer, start);
                if (end < 0) {
                    if (!done) break; // the block is still being written: wait for its end
                    end = n;
                }
                add(say, CODE_CUE);
                at = end;
                continue;
            }
            if (answer.startsWith("$$", start) || answer.startsWith("\\[", start)) {
                String close = answer.charAt(start) == '$' ? "$$" : "\\]";
                int end = answer.indexOf(close, start + 2);
                if (end < 0) {
                    if (!done) break;
                    end = n - close.length();
                }
                add(say, MATH_CUE);
                at = Math.min(n, end + close.length());
                continue;
            }
            int end = sentenceEnd(answer, start, done);
            if (end < 0) break;
            add(say, say(answer.substring(start, end)));
            at = end;
        }
        return at > from ? new Piece(say.toString(), at) : null;
    }

    private static void add(StringBuilder say, String words) {
        if (words.isEmpty()) return;
        if (say.length() > 0) say.append(' ');
        say.append(words);
    }

    private static boolean lineStart(String text, int at) {
        for (int i = at - 1; i >= 0; i--) {
            char c = text.charAt(i);
            if (c == '\n') return true;
            if (c != ' ' && c != '\t') return false;
        }
        return true;
    }

    /** Where the block of code that opens at {@code open} is over: after the line that closes it. -1: not yet. */
    private static int fenceEnd(String text, int open) {
        String fence = text.substring(open, open + 3);
        int line = text.indexOf('\n', open);
        while (line >= 0) {
            int start = line + 1;
            while (start < text.length() && (text.charAt(start) == ' ' || text.charAt(start) == '\t')) start++;
            if (text.startsWith(fence, start)) {
                int end = text.indexOf('\n', start);
                return end < 0 ? text.length() : end + 1;
            }
            line = text.indexOf('\n', start);
        }
        return -1;
    }

    private static final Pattern LIST_NUMBER = Pattern.compile("^[ \\t]*\\d{1,3}$");
    private static final Pattern ABBREVIATION = Pattern.compile(
            "(?:^|[^\\p{L}])(?:Mr|Mrs|Ms|Dr|Prof|St|Mt|Jr|Sr|vs|No|approx|e\\.g|i\\.e|\\p{Lu})$");

    /** Just past the sentence that starts at {@code start}; -1 when it has no end yet. */
    private static int sentenceEnd(String text, int start, boolean done) {
        final int n = text.length();
        for (int i = start; i < n; i++) {
            char c = text.charAt(i);
            if (c == '\n') return i + 1; // a line is at most one thing to say: a paragraph, a heading, an item of a list
            int run = i - start;
            if (c == '.' || c == '!' || c == '?' || c == '\u2026') {
                int after = i + 1;
                while (after < n && ".!?\u2026".indexOf(text.charAt(after)) >= 0) after++;
                while (after < n && "\"')]*_\u201d\u2019".indexOf(text.charAt(after)) >= 0) after++;
                if (after >= n) {
                    if (done) return n;
                    return -1; // "3." may go on as "3.5", "e." as "e.g."
                }
                if (!Character.isWhitespace(text.charAt(after))) continue; // 3.5, example.com, a.m.
                if (c == '.') {
                    String before = text.substring(start, i);
                    int line = before.lastIndexOf('\n') + 1;
                    if (LIST_NUMBER.matcher(before.substring(line)).matches()) continue; // "1. First"
                    if (ABBREVIATION.matcher(before).find()) continue;
                }
                return after;
            }
            if (run > LONG_SENTENCE && (c == ',' || c == ';' || c == ':') && i + 1 < n && text.charAt(i + 1) == ' ') return i + 1;
            if (run > LONG_SENTENCE * 2 && c == ' ') return i + 1;
        }
        return done && start < n ? n : -1;
    }

    // ---- words for a run of Markdown ---------------------------------------------------------------------

    private static final Pattern IMAGE = Pattern.compile("!\\[([^\\]]*)\\]\\([^)\\s]*\\)");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]+)\\]\\([^)\\s]*\\)");
    private static final Pattern FOOTNOTE = Pattern.compile("\\[\\^?\\d{1,3}\\]");
    private static final Pattern TAG = Pattern.compile("</?[a-zA-Z][^>\\n]{0,80}>");
    private static final Pattern RULE = Pattern.compile("^\\s*(?:[-*_]\\s*){3,}$");
    private static final Pattern TABLE_RULE = Pattern.compile("^\\s*\\|?[\\s:|-]*-[\\s:|-]*$");
    private static final Pattern LINE_MARK = Pattern.compile("^\\s*(?:#{1,6}\\s+|>+\\s?|[-*+\u2022]\\s+(?:\\[[ xX]\\]\\s+)?|\\d{1,3}[.)]\\s+)+");
    private static final Pattern CODE_SPAN = Pattern.compile("`([^`\\n]*)`");
    private static final Pattern EMAIL = Pattern.compile("\\b([\\w.+-]+)@([\\w-]+(?:\\.[\\w-]+)+)");
    private static final Pattern URL = Pattern.compile("\\bhttps?://(?:www\\.)?([^\\s/)>\\]]+)[^\\s)>\\]]*");
    private static final Pattern DOMAIN = Pattern.compile(
            "\\b(?:www\\.)?((?:[a-zA-Z0-9-]+\\.)+(?:com|org|net|io|dev|ai|app|gov|edu|co|uk|de|fr|us|ca|info|me))\\b(?:/[^\\s)>\\]]*)?");
    private static final Pattern MONEY = Pattern.compile(
            "(-)?([$\u20ac\u00a3])(-)?(\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.(\\d+))?(?:\\s?(thousand|million|billion|trillion|bn|[kKmMbB])\\b)?");
    private static final Pattern PERCENT = Pattern.compile("(\\d)\\s?%");
    private static final Pattern DEGREES = Pattern.compile("(\\d)\\s?\u00b0\\s?([CF])?(?![A-Za-z])");
    private static final Pattern TIME = Pattern.compile("\\b(\\d{1,2}):(\\d{2})(?::\\d{2})?(?:\\s?([AaPp])\\.?[Mm]\\b\\.?)?");
    private static final Pattern DATE_ISO = Pattern.compile("\\b(\\d{4})-(\\d{2})-(\\d{2})\\b");
    private static final Pattern DATE_US = Pattern.compile("\\b(\\d{1,2})/(\\d{1,2})/(\\d{4})\\b");
    private static final Pattern FRACTION = Pattern.compile("(?<![\\w/.,])(\\d{1,2})/(\\d{1,2})(?![\\w/])");
    private static final Pattern UNIT = Pattern.compile(
            "(\\d)\\s?(km/h|mph|kHz|MHz|GHz|Hz|km|kg|cm|mm|GB|MB|KB|TB|ms|lbs|lb|oz|ft|hrs|hr|min|x)(?![\\w/])");
    private static final Pattern RANGE_DASH = Pattern.compile("(?<![\\w.,-])(\\d+(?:\\.\\d+)?)\\s?[\u2013\u2014]\\s?(\\d+(?:\\.\\d+)?)(?![\\w-])");
    private static final Pattern RANGE_HYPHEN = Pattern.compile("(?<![\\w.,-])(\\d+(?:\\.\\d+)?)-(\\d+(?:\\.\\d+)?)(?![\\w-]|\\.\\d)");
    private static final Pattern NUMBER = Pattern.compile(
            "(?<![\\w.,]|\\d[-:])(-(?=\\d))?(\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.(\\d+))?(?![\\w]|[.,]\\d)");
    private static final Pattern HASH_NUMBER = Pattern.compile("#(\\d)");
    private static final Pattern ABOUT = Pattern.compile("(?<![\\w~])~\\s?(?=\\d)");
    private static final Pattern EMPHASIS = Pattern.compile("(\\*\\*\\*|\\*\\*|__|~~)");
    private static final Pattern STAR = Pattern.compile("(?<![\\w*])\\*(?=\\S)|(?<=\\S)\\*(?![\\w*])");
    private static final Pattern UNDERSCORE = Pattern.compile("(?<![\\w])_(?=\\S)|(?<=\\S)_(?![\\w])");
    private static final Pattern SPACES = Pattern.compile("\\s+");

    private static final String[] MONTHS = {"January", "February", "March", "April", "May", "June", "July", "August",
            "September", "October", "November", "December"};
    private static final String[] DIGITS = {"zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine"};
    private static final String[][] UNITS = {
            {"km/h", "kilometers per hour"}, {"mph", "miles per hour"}, {"kHz", "kilohertz"}, {"MHz", "megahertz"},
            {"GHz", "gigahertz"}, {"Hz", "hertz"}, {"km", "kilometers"}, {"kg", "kilograms"}, {"cm", "centimeters"},
            {"mm", "millimeters"}, {"GB", "gigabytes"}, {"MB", "megabytes"}, {"KB", "kilobytes"}, {"TB", "terabytes"},
            {"ms", "milliseconds"}, {"lbs", "pounds"}, {"lb", "pounds"}, {"oz", "ounces"}, {"ft", "feet"},
            {"hrs", "hours"}, {"hr", "hours"}, {"min", "minutes"}, {"x", "times"}};
    /** Written sign, spoken word. Applied in this order, each with spaces around the word. */
    private static final String[][] SIGNS = {
            {"->", "to"}, {"=>", "gives"}, {"\u2192", "to"}, {"\u21d2", "gives"}, {"\u2190", "from"}, {"<=", "at most"},
            {">=", "at least"}, {"\u2264", "at most"}, {"\u2265", "at least"}, {"\u2260", "is not"}, {"!=", "is not"},
            {"\u2248", "about"}, {"\u00d7", "times"}, {"\u00f7", "divided by"}, {"\u00b1", "plus or minus"},
            {"&", "and"}, {"+", "plus"}, {"=", "equals"}, {"<", "less than"}, {">", "greater than"}, {"@", "at"}};
    private static final String[][] ABBREVIATIONS = {
            {"e.g.,", "for example,"}, {"e.g.", "for example"}, {"i.e.,", "that is,"}, {"i.e.", "that is"},
            {"etc.", "et cetera."}, {"vs.", "versus"}, {"approx.", "approximately"}, {"w/o", "without"}, {"w/", "with "}};

    /** The words for a run of Markdown that holds no block of code. Empty when there is nothing in it to say. */
    static String say(String markdown) {
        StringBuilder out = new StringBuilder();
        for (String line : markdown.split("\n")) {
            String words = line(line);
            if (words.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(words);
            char last = words.charAt(words.length() - 1);
            char before = words.length() > 1 ? words.charAt(words.length() - 2) : ' ';
            boolean closed = (last == ')' || last == '"') && ".!?".indexOf(before) < 0;
            if (Character.isLetterOrDigit(last) || closed) out.append('.'); // a heading, an item: a pause after it
            else if (last == ':') out.setCharAt(out.length() - 1, '.');
        }
        return out.toString();
    }

    private static String line(String line) {
        if (RULE.matcher(line).matches() || TABLE_RULE.matcher(line).matches()) return "";
        String s = LINE_MARK.matcher(line).replaceFirst("");
        if (s.trim().startsWith("|")) { // a row of a table: its cells, one after the other
            s = s.trim().replaceAll("^\\|", "").replaceAll("\\|\\s*$", "").replaceAll("\\s*\\|\\s*", ", ");
        }
        s = IMAGE.matcher(s).replaceAll("$1");
        s = LINK.matcher(s).replaceAll("$1");
        s = FOOTNOTE.matcher(s).replaceAll("");
        s = TAG.matcher(s).replaceAll(" ");
        s = codeSpans(s);
        s = s.replace("\\(", "").replace("\\)", "").replace("$$", "");
        s = addresses(s);
        for (String[] pair : ABBREVIATIONS) s = replaceWord(s, pair[0], pair[1]);
        s = money(s);
        s = PERCENT.matcher(s).replaceAll("$1 percent");
        s = degrees(s);
        s = dates(s);
        s = times(s);
        s = units(s);
        s = fractions(s);
        s = RANGE_DASH.matcher(s).replaceAll("$1 to $2");
        s = ranges(s);
        s = HASH_NUMBER.matcher(s).replaceAll("number $1");
        s = ABOUT.matcher(s).replaceAll("about ");
        s = numbers(s);
        s = EMPHASIS.matcher(s).replaceAll("");
        s = STAR.matcher(s).replaceAll("");
        s = UNDERSCORE.matcher(s).replaceAll("");
        s = signs(s);
        s = plain(s);
        return SPACES.matcher(s).replaceAll(" ").trim();
    }

    /** `like_this` in the text is a name to be said, without the marks and with its parts apart. */
    private static String codeSpans(String s) {
        Matcher m = CODE_SPAN.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String inner = m.group(1).replace('_', ' ').replaceAll("[(){}\\[\\];]", " ").replaceAll("(?<=\\p{Ll})(?=\\p{Lu})", " ");
            m.appendReplacement(out, Matcher.quoteReplacement(inner));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String addresses(String s) {
        Matcher m = EMAIL.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String said = m.group(1).replace(".", " dot ").replace("_", " underscore ").replace("+", " plus ").replace("-", " dash ")
                    + " at " + m.group(2).replace(".", " dot ");
            m.appendReplacement(out, Matcher.quoteReplacement(said));
        }
        m.appendTail(out);
        m = URL.matcher(out.toString());
        out = new StringBuffer();
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(m.group(1).replace(".", " dot ")));
        m.appendTail(out);
        m = DOMAIN.matcher(out.toString());
        out = new StringBuffer();
        while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(m.group(1).replace(".", " dot ")));
        m.appendTail(out);
        return out.toString();
    }

    private static String replaceWord(String s, String written, String spoken) {
        int at = 0;
        StringBuilder out = null;
        while (true) {
            int found = indexOfIgnoreCase(s, written, at);
            if (found < 0) break;
            boolean alone = found == 0 || !Character.isLetterOrDigit(s.charAt(found - 1));
            if (out == null) out = new StringBuilder();
            out.append(s, at, found);
            if (alone) out.append(spoken);
            else out.append(s, found, found + written.length());
            at = found + written.length();
        }
        return out == null ? s : out.append(s, at, s.length()).toString();
    }

    private static int indexOfIgnoreCase(String s, String part, int from) {
        for (int i = from; i + part.length() <= s.length(); i++) {
            if (s.regionMatches(true, i, part, 0, part.length())) return i;
        }
        return -1;
    }

    /** "$1,234.56" as "1 thousand 234 dollars and 56 cents", "$3.5 million" as "3 point 5 million dollars". */
    private static String money(String s) {
        Matcher m = MONEY.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            long whole = parse(m.group(4));
            if (whole < 0) continue;
            String sign = m.group(2);
            String one = sign.equals("$") ? "dollar" : sign.equals("\u20ac") ? "euro" : "pound";
            String part = sign.equals("\u00a3") ? "pence" : "cents";
            String cents = m.group(5), scale = scale(m.group(6));
            StringBuilder said = new StringBuilder(m.group(1) != null || m.group(3) != null ? "minus " : "");
            if (scale == null && cents != null && cents.length() == 2) {
                int c = Integer.parseInt(cents);
                if (whole > 0 || c == 0) said.append(count(whole)).append(' ').append(one).append(whole == 1 ? "" : "s");
                if (whole > 0 && c > 0) said.append(" and ");
                if (c > 0) said.append(c).append(' ').append(c == 1 && part.equals("cents") ? "cent" : part);
            } else {
                said.append(count(whole));
                if (cents != null) said.append(" point ").append(cents);
                if (scale != null) said.append(' ').append(scale);
                said.append(' ').append(one).append(whole == 1 && cents == null && scale == null ? "" : "s");
            }
            m.appendReplacement(out, Matcher.quoteReplacement(said.toString()));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String scale(String written) {
        if (written == null) return null;
        switch (written) {
            case "k": case "K": return "thousand";
            case "m": case "M": return "million";
            case "b": case "B": case "bn": return "billion";
            default: return written;
        }
    }

    private static String degrees(String s) {
        Matcher m = DEGREES.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String scale = m.group(2) == null ? "" : m.group(2).equals("C") ? " Celsius" : " Fahrenheit";
            m.appendReplacement(out, m.group(1) + " degrees" + scale);
        }
        m.appendTail(out);
        return out.toString();
    }

    /** "2026-12-21" and "12/21/2026" as "December 21, 2026". */
    private static String dates(String s) {
        Matcher m = DATE_ISO.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            int month = Integer.parseInt(m.group(2)), day = Integer.parseInt(m.group(3));
            if (month < 1 || month > 12 || day < 1 || day > 31) continue;
            m.appendReplacement(out, MONTHS[month - 1] + " " + day + ", " + m.group(1));
        }
        m.appendTail(out);
        m = DATE_US.matcher(out.toString());
        out = new StringBuffer();
        while (m.find()) {
            int month = Integer.parseInt(m.group(1)), day = Integer.parseInt(m.group(2));
            if (month < 1 || month > 12 || day < 1 || day > 31) continue;
            m.appendReplacement(out, MONTHS[month - 1] + " " + day + ", " + m.group(3));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** A time stays a time, which the voice reads as one: "3:45pm" as "3:45 PM", "3:00 PM" as "3 PM", "9:00" as "9 o'clock", "12:30:45" as "12:30". */
    private static String times(String s) {
        Matcher m = TIME.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            int hour = Integer.parseInt(m.group(1)), minute = Integer.parseInt(m.group(2));
            if (hour > 24 || minute > 59) continue;
            String half = m.group(3) == null ? "" : " " + m.group(3).toUpperCase(java.util.Locale.ROOT) + "M";
            String said = minute == 0 ? (half.isEmpty() ? hour + " o'clock" : hour + half) : hour + ":" + m.group(2) + half;
            m.appendReplacement(out, Matcher.quoteReplacement(said));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String units(String s) {
        Matcher m = UNIT.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String word = m.group(2);
            for (String[] unit : UNITS) {
                if (unit[0].equals(word)) {
                    word = unit[1];
                    break;
                }
            }
            m.appendReplacement(out, m.group(1) + " " + Matcher.quoteReplacement(word));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String fractions(String s) {
        Matcher m = FRACTION.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String f = m.group(1) + "/" + m.group(2);
            String said = f.equals("1/2") ? "one half" : f.equals("1/3") ? "one third" : f.equals("2/3") ? "two thirds"
                    : f.equals("1/4") ? "one quarter" : f.equals("3/4") ? "three quarters" : f.equals("24/7") ? "24 7"
                    : m.group(1) + " over " + m.group(2);
            m.appendReplacement(out, said);
        }
        m.appendTail(out);
        return out.toString();
    }

    /** "20-25" as "20 to 25": only where the second is the larger and neither is a single digit ("3-5" may be a score). */
    private static String ranges(String s) {
        Matcher m = RANGE_HYPHEN.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            double a, b;
            try {
                a = Double.parseDouble(m.group(1));
                b = Double.parseDouble(m.group(2));
            } catch (NumberFormatException e) {
                continue;
            }
            if (a < 10 || b <= a) continue;
            m.appendReplacement(out, m.group(1) + " to " + m.group(2));
        }
        m.appendTail(out);
        return out.toString();
    }

    private static String numbers(String s) {
        Matcher m = NUMBER.matcher(s);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String whole = m.group(2), fraction = m.group(3);
            StringBuilder said = new StringBuilder();
            if (m.group(1) != null) {
                // a hyphen right after a word joins ("covid-19"), one that stands free is a minus
                if (m.start() > 0 && !Character.isWhitespace(s.charAt(m.start() - 1)) && s.charAt(m.start() - 1) != '(') said.append(' ');
                else said.append("minus ");
            }
            if (whole.length() >= 2 && whole.charAt(0) == '0' && fraction == null && whole.indexOf(',') < 0) {
                for (int i = 0; i < whole.length(); i++) said.append(i > 0 ? " " : "").append(DIGITS[whole.charAt(i) - '0']); // a code
            } else {
                long value = parse(whole);
                if (value < 0) continue; // too long to be a quantity: left as written
                boolean year = whole.indexOf(',') < 0 && value >= 1900 && value < 2100;
                said.append(year ? whole : count(value));
                if (fraction != null) said.append(" point ").append(fraction);
            }
            m.appendReplacement(out, Matcher.quoteReplacement(said.toString()));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** The whole number written as "1,234" or "1234"; -1 when it is not one below a trillion. */
    private static long parse(String digits) {
        String plain = digits.replace(",", "");
        if (plain.isEmpty() || plain.length() > 12) return -1;
        try {
            return Long.parseLong(plain);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 1234567 as "1 million 234 thousand 567": the voice reads what is below a thousand itself. */
    static String count(long value) {
        if (value < 1000) return Long.toString(value);
        String[] names = {"", " thousand", " million", " billion"};
        StringBuilder out = new StringBuilder();
        long rest = value;
        for (int i = 3; i >= 0; i--) {
            long unit = 1;
            for (int j = 0; j < i; j++) unit *= 1000;
            long part = rest / unit;
            rest %= unit;
            if (part == 0) continue;
            if (out.length() > 0) out.append(' ');
            out.append(part).append(names[i]);
        }
        return out.toString();
    }

    private static String signs(String s) {
        for (String[] sign : SIGNS) {
            if (s.contains(sign[0])) s = s.replace(sign[0], " " + sign[1] + " ");
        }
        return s.replace("~", " ").replace(" / ", " or ").replace("/", " ");
    }

    /** Without what is left of the markup, and without pictures: a voice makes a noise of them or reads their names. */
    private static String plain(String s) {
        StringBuilder out = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); ) {
            int c = s.codePointAt(i);
            i += Character.charCount(c);
            if (c == '`' || c == '*' || c == '#' || c == '|' || c == '\\' || c == '{' || c == '}' || c == '[' || c == ']'
                    || c == '^' || c == '$' || c == '_') {
                out.append(' ');
                continue;
            }
            if (c == 0x2014 || c == 0x2013) { // a dash between words is a pause
                out.append(", ");
                continue;
            }
            int type = Character.getType(c);
            if (c >= 0x1F000 || type == Character.OTHER_SYMBOL || type == Character.SURROGATE || type == Character.PRIVATE_USE
                    || type == Character.FORMAT || type == Character.NON_SPACING_MARK && c >= 0xFE00 && c <= 0xFE0F) {
                continue; // an emoji, an arrow, a box
            }
            out.appendCodePoint(c);
        }
        return out.toString().replaceAll("\\s+([,.;:!?])", "$1").replaceAll(",\\s*,", ",").replaceAll("^[,;:\\s]+", "");
    }
}
