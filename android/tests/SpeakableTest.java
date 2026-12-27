package com.seldomsolemn.disconnect;

import java.util.ArrayList;
import java.util.List;

/** Tries {@link Speakable} on this computer: javac, then java com.seldomsolemn.disconnect.SpeakableTest */
public final class SpeakableTest {
    private static int failures;

    private static void check(String want, String got, String what) {
        if (!want.equals(got)) {
            failures++;
            System.out.println("FAIL " + what + ":\n  wanted " + want + "\n  got    " + got);
        }
    }

    private static void say(String markdown, String want) {
        check(want, Speakable.say(markdown), markdown);
    }

    /** What is said of an answer that arrives in pieces of {@code step} characters, each piece on a line. */
    private static String streamed(String answer, int step) {
        StringBuilder out = new StringBuilder();
        int from = 0;
        for (int shown = Math.min(step, answer.length()); ; shown = Math.min(shown + step, answer.length())) {
            boolean done = shown == answer.length();
            while (true) {
                Speakable.Piece piece = Speakable.next(answer.substring(0, shown), from, done);
                if (piece == null) break;
                if (piece.next <= from) throw new IllegalStateException("no progress at " + from);
                from = piece.next;
                if (!piece.say.isEmpty()) out.append(piece.say).append('\n');
            }
            if (done) break;
        }
        return out.toString();
    }

    private static List<String> pieces(String answer, boolean done) {
        List<String> out = new ArrayList<>();
        int from = 0;
        while (true) {
            Speakable.Piece piece = Speakable.next(answer, from, done);
            if (piece == null) break;
            from = piece.next;
            out.add(piece.say);
        }
        return out;
    }

    public static void main(String[] args) {
        // ---- markup
        say("Plain words stay as they are.", "Plain words stay as they are.");
        say("This is **bold**, *slanted*, __also bold__, _also slanted_ and ~~gone~~.", "This is bold, slanted, also bold, also slanted and gone.");
        say("## A heading", "A heading.");
        say("- first item\n- second item", "first item. second item.");
        say("1. Preheat the oven\n2. Mix the flour", "Preheat the oven. Mix the flour.");
        say("- [x] done\n- [ ] open", "done. open.");
        say("> quoted words", "quoted words.");
        say("See [the docs](https://example.org/a/b?c=1) for more.", "See the docs for more.");
        say("![a cat](cat.png) sits here[1].", "a cat sits here.");
        say("Use `max_tokens` or `getUserName()` here.", "Use max tokens or get User Name here.");
        say("| Name | Age |\n|------|-----|\n| Ann | 31 |", "Name, Age. Ann, 31.");
        say("---", "");
        say("Line one<br>line two", "Line one line two.");
        say("Here it comes:", "Here it comes.");
        say("Done \uD83D\uDE42 \u2705 really\u2014yes \u2192 good", "Done really, yes to good.");
        say("snake_case stays a word", "snake case stays a word.");

        // ---- numbers, the way the voice was taught them
        say("It has 123 pages.", "It has 123 pages.");
        say("In 2024 and 1999.", "In 2024 and 1999.");
        say("About 1234 or 12,345 of them.", "About 1 thousand 234 or 12 thousand 345 of them.");
        say("Exactly 2,500,000 and 1002003004.", "Exactly 2 million 500 thousand and 1 billion 2 million 3 thousand 4.");
        say("Pi is 3.14 and -12.5 is below.", "Pi is 3 point 14 and minus 12 point 5 is below.");
        say("Agent 007 and room 0600.", "Agent zero zero seven and room zero six zero zero.");
        say("Version 1.2.3 is out.", "Version 1.2.3 is out.");
        say("Between 20-25 or 3-5, pages 5\u20137.", "Between 20 to 25 or 3-5, pages 5 to 7.");
        say("covid-19 and a 20-year-old.", "covid-19 and a 20-year-old.");
        say("It rose 45% and 3.5 %.", "It rose 45 percent and 3 point 5 percent.");
        say("That is #1.", "That is number 1.");
        say("It takes ~2 minutes and ~ 1,500 steps.", "It takes about 2 minutes and about 1 thousand 500 steps.");
        check("999", Speakable.count(999), "count");
        check("1 thousand", Speakable.count(1000), "count");
        check("20 thousand 5", Speakable.count(20005), "count");

        // ---- money
        say("It costs $5.", "It costs 5 dollars.");
        say("It costs $1 or $1.00.", "It costs 1 dollar or 1 dollar.");
        say("It costs $4.59, not $0.10.", "It costs 4 dollars and 59 cents, not 10 cents.");
        say("A budget of $1,234.56.", "A budget of 1 thousand 234 dollars and 56 cents.");
        say("Worth $3.5 million or $20k or $2B.", "Worth 3 point 5 million dollars or 20 thousand dollars or 2 billion dollars.");
        say("Only \u20ac500 and \u00a31.50.", "Only 500 euros and 1 pound and 50 pence.");
        say("A loss of -$500.", "A loss of minus 500 dollars.");

        // ---- time, dates, measures
        say("Meet at 3:45 PM or 3:00 pm.", "Meet at 3:45 PM or 3 PM.");
        say("The train leaves at 14:05 and 9:00.", "The train leaves at 14:05 and 9 o'clock.");
        say("At 7:30pm, after 12:30:45 and 6:15 a.m.", "At 7:30 PM, after 12:30 and 6:15 AM.");
        say("The ratio is 16:9.", "The ratio is 16:9.");
        say("On 2026-12-21 or 7/4/2026.", "On December 21, 2026 or July 4, 2026.");
        say("It is 72\u00b0F, or 22 \u00b0C, a turn of 90\u00b0.", "It is 72 degrees Fahrenheit, or 22 degrees Celsius, a turn of 90 degrees.");
        say("Drive 60 mph or 100km/h for 5 km.", "Drive 60 miles per hour or 100 kilometers per hour for 5 kilometers.");
        say("A 16GB stick, 3x faster in 20ms.", "A 16 gigabytes stick, 3 times faster in 20 milliseconds.");
        say("Add 1/2 cup and 3/4 of it, open 24/7.", "Add one half cup and three quarters of it, open 24 7.");

        // ---- signs and addresses
        say("Salt & pepper, 2 + 2 = 4.", "Salt and pepper, 2 plus 2 equals 4.");
        say("Write to jane.smith@example.com today.", "Write to jane dot smith at example dot com today.");
        say("Go to https://www.example.com/path?x=1 now.", "Go to example dot com now.");
        say("Try example.org or docs.python.org/3/.", "Try example dot org or docs dot python dot org.");
        say("Fruit, e.g. apples, i.e. the red ones, etc.", "Fruit, for example apples, that is the red ones, et cetera.");
        say("Cats vs. dogs and/or birds.", "Cats versus dogs and or birds.");
        say("Inline $x^2$ math \\(a+b\\).", "Inline x 2 math a plus b.");

        // ---- pieces: whole sentences only, as soon as they are whole
        check("[]", pieces("Hello the", false).toString(), "half a sentence waits");
        check("[Hello there.]", pieces("Hello there. How are", false).toString(), "a whole one is said");
        check("[Hello there. How are.]", pieces("Hello there. How are", true).toString(), "the end of the answer closes the last one");
        check("[]", pieces("The value is 3.", false).toString(), "a point at the very end may still be a decimal point");
        check("[The value is 3 point 5 exactly.]", pieces("The value is 3.5 exactly. ", false).toString(), "and was one");
        check("[Dr. Smith and J. R. Jones met at 5 p.m. today.]", pieces("Dr. Smith and J. R. Jones met at 5 p.m. today. ", false).toString(),
                "titles and initials do not end a sentence");
        check("[First step. Second step.]", pieces("1. First step\n2. Second step\n", false).toString(), "the number of a list item is not a sentence");
        check("[Really?! Yes.]", pieces("Really?! Yes. ", false).toString(), "several marks end one sentence");
        check("[\"Stop.\" She did.]", pieces("\"Stop.\" She did. ", false).toString(), "a closing quote stays with its sentence");

        // ---- code is on the screen, not in the ear
        String withCode = "Here is the loop:\n\n```python\nfor i in range(3):\n    print(i)\n```\n\nIt prints three numbers.";
        check("[Here is the loop. " + Speakable.CODE_CUE + " It prints three numbers.]", pieces(withCode, true).toString(), "a block of code is one short sentence");
        check("[Here is the loop.]", pieces("Here is the loop:\n\n```python\nfor i in", false).toString(), "a block that is still being written waits");
        check("[Here is the loop. " + Speakable.CODE_CUE + "]", pieces("Here is the loop:\n\n```python\nfor i in", true).toString(), "unless the answer ends in it");
        check("[" + Speakable.CODE_CUE + "]", pieces("~~~\nx = 1\n~~~\n", false).toString(), "the other kind of fence");
        check("[Use three backticks in a row. Done.]", pieces("Use three ``` backticks in a row. Done. ", false).toString(), "a fence in the middle of a line is not a block");
        check("[The area is. " + Speakable.MATH_CUE + " So it grows.]", pieces("The area is\n$$A = \\pi r^2$$\nSo it grows.", true).toString(), "a formula on its own lines");
        check("[]", pieces("", true).toString(), "nothing");
        check("[]", pieces("   \n\n", true).toString(), "only space");
        check("[]", pieces("---\n", true).toString().replace("[]", "[]"), "only markup says nothing");

        // ---- however the answer arrives, the same is said, and nothing twice
        String answer = "Sure! Paris is the capital of France. It has about 2,100,000 people.\n\n## Getting there\n\n"
                + "- By train: 2 hours from London\n- By plane: $120 or so\n\n```sh\ncurl example.com\n```\n\nAnything else? I am here.";
        String whole = streamed(answer, answer.length());
        for (int step : new int[] {1, 2, 3, 7, 16, 50}) check(whole.replace("\n", " "), streamed(answer, step).replace("\n", " "), "streamed by " + step);
        check("Sure! Paris is the capital of France. It has about 2 million 100 thousand people. Getting there. By train: 2 hours from London."
                + " By plane: 120 dollars or so. " + Speakable.CODE_CUE + " Anything else? I am here. ", whole.replace("\n", " "), "the whole answer");
        check("Sure!\n", streamed(answer, 1).substring(0, 6), "the first sentence is said alone, as soon as it is whole");

        // a sentence without an end is cut at a comma, and then anywhere
        StringBuilder longOne = new StringBuilder();
        for (int i = 0; i < 60; i++) longOne.append("and then it went on, ");
        List<String> cut = pieces(longOne.toString(), false);
        if (cut.size() < 3) check("several pieces", cut.size() + " pieces", "a very long sentence is cut");
        for (String piece : cut) if (piece.length() > 620) check("at most 620", String.valueOf(piece.length()), "piece length");
        StringBuilder noCommas = new StringBuilder();
        for (int i = 0; i < 200; i++) noCommas.append("word ");
        if (pieces(noCommas.toString(), false).isEmpty()) check("some pieces", "none", "even without a comma");

        if (failures == 0) System.out.println("SpeakableTest: all passed");
        else {
            System.out.println("SpeakableTest: " + failures + " failed");
            System.exit(1);
        }
    }
}
