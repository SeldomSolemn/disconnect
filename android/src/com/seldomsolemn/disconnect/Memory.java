package com.seldomsolemn.disconnect;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * Your memory as the model on the phone is given it, with no Android in it so that it can be tried on a computer
 * (tests/MemoryTest.java). The server keeps the memory (qwenchat/memory.py in this repository); the phone keeps a
 * copy ({@link MemoryStore}) and uses it the same way, so the model here knows what the one there knows, with no
 * connection:
 *
 * <ul>
 * <li>the core block, a short text you write yourself, goes after the instructions, where the model reads it once
 * and keeps it (it is part of what is read ahead while the phone is idle);</li>
 * <li>of the facts, the few that share a telling word with your message are put after that message, and stay
 * with it, so that the chat shows which ones the reply was given.</li>
 * </ul>
 *
 * Nothing here is hidden from you: both texts are shown in Settings, Memory, in the words the model reads.
 */
final class Memory {
    /** What stands before the core block, in the server's words (memory.CORE_HEAD); the copy brings the current ones. */
    static final String CORE_HEAD = "About the user (notes the user keeps in the app's memory and can read and change there; "
            + "use them where they help, without pointing them out):\n";
    /** What stands before the facts that go with a message (memory.RECALL_HEAD). */
    static final String RECALL_HEAD = "[From the app's memory: notes the user approved in earlier conversations that may bear on this "
            + "message. Use them only where they help.";
    static final int MAX_RECALLED = 6, MAX_TERMS = 24;

    private static final Set<String> STOP = new HashSet<>(Arrays.asList(("a about above after again all also am an and any are as at be "
            + "because been before being below between both but by can could did do does doing down during each few for from further had "
            + "has have having he her here hers him his how i if in into is it its just me more most my no nor not now of off on once only "
            + "or other our ours out over own same she should so some such than that the their theirs them then there these they this "
            + "those through to too under until up very was we were what when where which while who whom why will with would you your "
            + "yours user users please tell know think want need like get got make made thing things something anything give show").split(" ")));

    private Memory() {}

    /** One fact of the copy. {@code from}, {@code to}: seconds since 1970, NaN when not known or still true. */
    static final class Fact {
        final long id;
        final String text;
        final double from, to;

        Fact(long id, String text, double from, double to) {
            this.id = id;
            this.text = text == null ? "" : text;
            this.from = from;
            this.to = to;
        }
    }

    /** The core block as the model reads it; "" when the block is empty. */
    static String coreSection(String text) {
        String clean = text == null ? "" : text.trim();
        return clean.isEmpty() ? "" : CORE_HEAD + clean;
    }

    /** The instructions with the core block after them. */
    static String withCore(String system, String section) {
        if (section == null || section.isEmpty()) return system;
        return system == null || system.isEmpty() ? section : system + "\n\n" + section;
    }

    private static String day(double seconds) {
        SimpleDateFormat format = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date((long) (seconds * 1000)));
    }

    /** A fact as the model reads it: its wording and, where known, when it held. */
    static String line(Fact f) {
        boolean from = !Double.isNaN(f.from), to = !Double.isNaN(f.to);
        if (from && to) return f.text + " (from " + day(f.from) + " until " + day(f.to) + "; no longer true)";
        if (to) return f.text + " (until " + day(f.to) + "; no longer true)";
        if (from) return f.text + " (since " + day(f.from) + ")";
        return f.text;
    }

    /** What is put after a message for the facts that go with it; "" without any. */
    static String note(List<String> lines, String head) {
        if (lines == null || lines.isEmpty()) return "";
        StringBuilder out = new StringBuilder(head == null || head.isEmpty() ? RECALL_HEAD : head);
        for (String line : lines) out.append("\n- ").append(line);
        return out.append("]").toString();
    }

    static String withRecall(String content, List<String> lines, String head) {
        String note = note(lines, head);
        return note.isEmpty() ? content : content + "\n\n" + note;
    }

    /** A word reduced to what its forms share: "drives", "driving" and "drive" are the same word here. */
    static String stem(String word) {
        String w = word;
        int n = w.length();
        if (n > 4 && w.endsWith("ies")) w = w.substring(0, n - 3) + "y";
        else if (n > 5 && w.endsWith("ing")) w = w.substring(0, n - 3);
        else if (n > 4 && w.endsWith("ed")) w = w.substring(0, n - 2);
        else if (n > 4 && w.endsWith("es")) w = w.substring(0, n - 2);
        else if (n > 3 && w.endsWith("s") && !w.endsWith("ss")) w = w.substring(0, n - 1);
        if (w.length() > 3 && w.endsWith("e")) w = w.substring(0, w.length() - 1);
        return w;
    }

    /** The words of a text that are worth looking for, each once, in their order. */
    static List<String> terms(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        String lower = (text.length() > 4000 ? text.substring(0, 4000) : text).toLowerCase(Locale.ROOT);
        Set<String> seen = new HashSet<>();
        int i = 0, n = lower.length();
        while (i < n && out.size() < MAX_TERMS) {
            while (i < n && !Character.isLetterOrDigit(lower.charAt(i))) i++;
            int start = i;
            while (i < n && Character.isLetterOrDigit(lower.charAt(i))) i++;
            if (i == start) break;
            String word = lower.substring(start, i);
            boolean number = Character.isDigit(word.charAt(0));
            if (STOP.contains(word) || word.length() < 3 && !number) continue;
            String stem = stem(word);
            if (seen.add(stem)) out.add(stem);
        }
        return out;
    }

    private static int tokens(String text) {
        return text.length() / 3 + 2;
    }

    /**
     * The facts to put after a message, the best first. A fact counts when it shares a word that few facts have, or
     * three words of any kind: one common word is not a reason to bring a fact up. Facts in {@code skip} (the chat
     * has them already) and facts that have not begun yet are left out, and the whole stays within
     * {@code budgetTokens}, the heading included.
     */
    static List<Fact> recall(List<Fact> facts, String message, Set<Long> skip, int budgetTokens, double now) {
        List<Fact> out = new ArrayList<>();
        List<String> wanted = terms(message);
        if (wanted.isEmpty() || facts == null || facts.isEmpty()) return out;
        List<Set<String>> words = new ArrayList<>();
        Map<String, Integer> count = new HashMap<>();
        for (Fact f : facts) {
            Set<String> own = new HashSet<>(terms(f.text));
            words.add(own);
            for (String term : wanted) if (own.contains(term)) count.put(term, count.containsKey(term) ? count.get(term) + 1 : 1);
        }
        int total = facts.size();
        long few = Math.max(1, Math.round(0.15 * total));
        final double[] score = new double[total];
        List<Integer> kept = new ArrayList<>();
        for (int i = 0; i < total; i++) {
            int shared = 0;
            boolean rare = false;
            for (String term : wanted) {
                if (!words.get(i).contains(term)) continue;
                shared++;
                int n = count.get(term);
                if (n <= few) rare = true;
                score[i] += Math.log(1 + (total - n + 0.5) / (n + 0.5));
            }
            if (shared >= 3 || rare) kept.add(i);
        }
        java.util.Collections.sort(kept, (a, b) -> score[a] != score[b] ? Double.compare(score[b], score[a])
                : Long.compare(facts.get(b).id, facts.get(a).id));
        int room = budgetTokens - tokens(RECALL_HEAD);
        for (int i : kept) {
            Fact f = facts.get(i);
            if (out.size() >= MAX_RECALLED) break;
            if (skip != null && skip.contains(f.id) || !Double.isNaN(f.from) && f.from > now) continue;
            int cost = tokens(line(f));
            if (cost > room) continue;
            room -= cost;
            out.add(f);
        }
        return out;
    }
}
