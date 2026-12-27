package com.seldomsolemn.disconnect;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Finds what a name the model gave stands for: the person in your contacts ("Sam", "sam lee"), the app ("maps",
 * "the camera app"), the conversation a reply goes to. The closest kind of match wins, and when several things
 * match equally well all of them are returned: which one is meant is then yours to say, never guessed.
 *
 * Nothing of Android is used, so that it can be tried on any computer (tests/NamesTest.java).
 */
final class Names {
    /** How well a name fits what was asked for; higher is closer, {@link #NONE} is no match. */
    static final int NONE = 0, INSIDE = 1, STARTS = 2, WORDS = 3, EXACT = 4;

    private Names() {}

    /** Small letters without accents, and anything that is no letter or digit as one space: "Zoë O'Neil-Lee" is "zoe o neil lee". */
    static String plain(String text) {
        if (text == null) return "";
        String flat = Normalizer.normalize(text, Normalizer.Form.NFD).replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT);
        return flat.replaceAll("[^\\p{L}\\p{N}]+", " ").trim();
    }

    /**
     * {@link #EXACT}: the same name. {@link #WORDS}: every word asked for is a word of the name ("sam" in "Sam Lee",
     * "lee sam" in "Sam Lee"). {@link #STARTS}: every word asked for begins a word of the name ("sam" in "Samantha
     * Roe"). {@link #INSIDE}: it is somewhere in the name ("tube" in "YouTube").
     */
    static int rank(String name, String query) {
        String n = plain(name), q = plain(query);
        if (n.isEmpty() || q.isEmpty()) return NONE;
        if (n.equals(q) || n.replace(" ", "").equals(q.replace(" ", ""))) return EXACT;
        String[] have = n.split(" "), want = q.split(" ");
        boolean whole = true, starts = true;
        for (String w : want) {
            boolean isWord = false, begins = false;
            for (String h : have) {
                if (h.equals(w)) isWord = true;
                if (h.startsWith(w)) begins = true;
            }
            whole &= isWord;
            starts &= begins;
        }
        if (whole) return WORDS;
        if (starts) return STARTS;
        return n.replace(" ", "").contains(q.replace(" ", "")) ? INSIDE : NONE;
    }

    /** The positions in {@code names} of those that fit {@code query} best, in their order; empty when none fits at all. */
    static List<Integer> best(List<String> names, String query) {
        int top = NONE;
        int[] ranks = new int[names.size()];
        for (int i = 0; i < ranks.length; i++) top = Math.max(top, ranks[i] = rank(names.get(i), query));
        List<Integer> out = new ArrayList<>();
        for (int i = 0; top != NONE && i < ranks.length; i++) if (ranks[i] == top) out.add(i);
        return out;
    }

    /** "the camera app" is "camera", "Open Spotify" is "Spotify": the words people and models put around an app's name. */
    static String appName(String said) {
        String name = said == null ? "" : said.trim();
        name = name.replaceFirst("(?i)^(open|launch|start)\\s+", "").replaceFirst("(?i)^(the|my)\\s+", "");
        String without = name.replaceFirst("(?i)\\s+(app|application)$", "");
        return without.isEmpty() ? name : without;
    }

    /** A phone number of somebody in the contacts, as one row of the contacts says it. */
    static final class Number {
        final long contact;
        final String name, number, kind;
        /** It can take text messages as far as the contacts say: marked mobile. */
        final boolean mobile;
        /** You have marked it as the one to use for this person. */
        final boolean preferred;

        Number(long contact, String name, String number, String kind, boolean mobile, boolean preferred) {
            this.contact = contact;
            this.name = name;
            this.number = number;
            this.kind = kind == null ? "" : kind;
            this.mobile = mobile;
            this.preferred = preferred;
        }
    }

    /** The digits of a number, without what is written between them. */
    static String digits(String number) {
        return number == null ? "" : number.replaceAll("[^0-9]", "");
    }

    /** Whether two numbers are one written two ways: "+1 (212) 555-0134" and "212-555-0134". */
    static boolean sameNumber(String a, String b) {
        String x = digits(a), y = digits(b);
        if (x.isEmpty() || y.isEmpty()) return false;
        if (x.equals(y)) return true;
        String longer = x.length() >= y.length() ? x : y, shorter = longer == x ? y : x;
        return shorter.length() >= 7 && longer.endsWith(shorter);
    }

    /**
     * The numbers {@code query} can mean, of the {@code rows} the contacts gave for it. Only the people whose name
     * fits best stay. Of one person with several numbers: the one you marked as preferred if there is one;
     * otherwise, for a text message, the mobile ones if there are any; otherwise all. One entry: that is the
     * number. Several: you are asked which.
     */
    static List<Number> numbers(List<Number> rows, String query, boolean forText) {
        List<String> names = new ArrayList<>();
        for (Number row : rows) names.add(row.name);
        Map<Long, List<Number>> people = new LinkedHashMap<>();
        for (int i : best(names, query)) {
            Number row = rows.get(i);
            if (digits(row.number).length() < 2) continue;
            List<Number> own = people.get(row.contact);
            if (own == null) people.put(row.contact, own = new ArrayList<>());
            boolean twice = false;
            for (int k = 0; k < own.size(); k++) {
                if (!sameNumber(own.get(k).number, row.number)) continue;
                twice = true;
                // of one number written twice, the row that says more about it stays
                if (row.preferred && !own.get(k).preferred || row.mobile && !own.get(k).mobile && !own.get(k).preferred) own.set(k, row);
            }
            if (!twice) own.add(row);
        }
        List<Number> out = new ArrayList<>();
        for (List<Number> own : people.values()) {
            List<Number> keep = new ArrayList<>();
            for (Number n : own) if (n.preferred) keep.add(n);
            if (keep.isEmpty() && forText) for (Number n : own) if (n.mobile) keep.add(n);
            for (Number n : keep.isEmpty() ? own : keep) {
                // the same person kept twice in the contacts, with the same number, is one choice
                boolean twice = false;
                for (Number have : out) twice |= plain(have.name).equals(plain(n.name)) && sameNumber(have.number, n.number);
                if (!twice) out.add(n);
            }
        }
        return out;
    }
}
