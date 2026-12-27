package com.seldomsolemn.disconnect;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/**
 * Tries {@link Memory} on this computer:
 * javac -d /tmp/t src/com/seldomsolemn/disconnect/Memory.java tests/MemoryTest.java && java -cp /tmp/t com.seldomsolemn.disconnect.MemoryTest
 */
public final class MemoryTest {
    private static int failures, checks;
    private static final double NAN = Double.NaN, NOW = 1.8e9;

    private static void check(boolean ok, String what) {
        checks++;
        if (ok) return;
        failures++;
        System.out.println("FAIL " + what);
    }

    private static List<Memory.Fact> facts() {
        String[] texts = {"User has a dog named Biscuit.", "User works as a nurse on night shifts.", "User lives in Lisbon.",
                "User works on a novel about lighthouses.", "User is learning to play the cello.", "User's sister Ines works in Porto.",
                "User prefers metric units.", "User drives an old Volvo."};
        List<Memory.Fact> out = new ArrayList<>();
        for (int i = 0; i < texts.length; i++) out.add(new Memory.Fact(i + 1, texts[i], NAN, NAN));
        return out;
    }

    private static String found(List<Memory.Fact> facts, String message) {
        StringBuilder out = new StringBuilder();
        for (Memory.Fact f : Memory.recall(facts, message, null, 256, NOW)) out.append(out.length() > 0 ? "|" : "").append(f.id);
        return out.toString();
    }

    public static void main(String[] args) {
        // the core block
        check(Memory.coreSection("  ").isEmpty(), "an empty block is nothing");
        check(Memory.coreSection("Is vegetarian.").equals(Memory.CORE_HEAD + "Is vegetarian."), "the block has its heading");
        check(Memory.withCore("Answer briefly.", Memory.coreSection("Is vegetarian.")).equals("Answer briefly.\n\n" + Memory.CORE_HEAD + "Is vegetarian."),
                "the block follows the instructions");
        check(Memory.withCore("Answer briefly.", "").equals("Answer briefly."), "no block: the instructions as they are");
        check(Memory.withCore("", Memory.coreSection("x")).equals(Memory.CORE_HEAD + "x"), "no instructions: the block alone");

        // words
        check(Memory.stem("drives").equals(Memory.stem("driving")) && Memory.stem("drive").equals(Memory.stem("drives")), "drive, drives, driving");
        check(Memory.stem("lighthouses").equals(Memory.stem("lighthouse")), "lighthouse, lighthouses");
        check(Memory.stem("parties").equals(Memory.stem("party")), "party, parties");
        check(Memory.terms("What should I feed my dog?").equals(Arrays.asList("feed", "dog")), "function words are left out: " + Memory.terms("What should I feed my dog?"));
        check(Memory.terms("").isEmpty() && Memory.terms(null).isEmpty(), "no text, no words");

        // which facts go with a message
        List<Memory.Fact> facts = facts();
        check(found(facts, "What should I feed my dog?").equals("1"), "a telling word brings the fact: " + found(facts, "What should I feed my dog?"));
        check(found(facts, "ideas for lighthouse scenes").equals("4"), "word forms match");
        check(found(facts, "I was driving yesterday").equals("8"), "driving finds drives");
        check(found(facts, "What is the capital of Australia?").isEmpty(), "nothing telling, nothing found");
        check(found(facts, "how does this work?").isEmpty(), "a word three facts share is not a reason");
        check(found(facts, "my night shifts at work are tiring").equals("2"), "with telling words next to it, it is");
        check(Memory.recall(facts, "my dog", new HashSet<>(Collections.singletonList(1L)), 256, NOW).isEmpty(), "what the chat has is skipped");
        check(Memory.recall(facts, "my dog, my cello, my Volvo, my novel, Lisbon, Porto and metric units", null, 256, NOW).size() == Memory.MAX_RECALLED, "at most six");
        int few = Memory.recall(facts, "my dog, my cello, my Volvo, my novel, Lisbon and Porto", null, 70, NOW).size();
        check(few > 0 && few < 6, "the budget holds: " + few);
        check(Memory.recall(Collections.singletonList(new Memory.Fact(1, "User moves to Porto.", NOW + 86400, NAN)), "Porto", null, 256, NOW).isEmpty(),
                "a fact that has not begun is left out");

        // as the model reads them
        check(Memory.line(new Memory.Fact(1, "User lives in Lisbon.", NAN, NAN)).equals("User lives in Lisbon."), "a plain fact");
        check(Memory.line(new Memory.Fact(1, "User lives in Lisbon.", 1609459200.0, NAN)).equals("User lives in Lisbon. (since 2021-01-01)"), "since");
        check(Memory.line(new Memory.Fact(1, "User lives in Lisbon.", 1609459200.0, 1738368000.0))
                .equals("User lives in Lisbon. (from 2021-01-01 until 2025-02-01; no longer true)"), "from and until");
        check(Memory.note(Collections.singletonList("User has a dog named Biscuit."), null).equals(Memory.RECALL_HEAD + "\n- User has a dog named Biscuit.]"), "the note");
        check(Memory.withRecall("hello", new ArrayList<>(), null).equals("hello"), "no facts: the message as it is");
        check(Memory.withRecall("hello", Collections.singletonList("x"), "[Head.").equals("hello\n\n[Head.\n- x]"), "the server's heading is used when the copy has it");

        System.out.println(failures == 0 ? "ok (" + checks + " checks)" : failures + " of " + checks + " checks failed");
        if (failures != 0) System.exit(1);
    }
}
