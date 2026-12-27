package com.seldomsolemn.disconnect;

import java.util.Locale;

/**
 * What a word the model wrote for a tool stands for: "resume" is play, "louder" is up, "yes" is on. A small model
 * does not always pick the word a tool asks for, and a call that is plainly meant should not fail over it. What
 * is not plainly meant is not guessed: the answer is then none, and the model is told what the tool takes.
 *
 * Nothing of Android is used, so that it can be tried on any computer (tests/MeantTest.java).
 */
final class Meant {
    private Meant() {}

    /** "resume" is "play", "skip" is "next": the one of play, pause, next, previous, toggle, now_playing that was meant, or null. */
    static String mediaAction(String said) {
        String word = said.toLowerCase(Locale.ROOT).replaceAll("[^a-z]+", " ").trim();
        if (word.isEmpty()) return null;
        if (word.contains("now playing") || word.startsWith("what") || word.equals("status") || word.equals("info") || word.equals("current")
                || word.equals("playing") || word.equals("get") || word.equals("song") || word.equals("title")) return "now_playing";
        if (word.equals("toggle") || word.equals("play pause") || word.equals("playpause")) return "toggle";
        if (word.startsWith("prev") || word.equals("back") || word.equals("last") || word.equals("rewind")) return "previous";
        if (word.startsWith("next") || word.startsWith("skip") || word.equals("forward")) return "next";
        if (word.startsWith("pause") || word.startsWith("stop") || word.equals("halt")) return "pause";
        if (word.startsWith("play") || word.startsWith("resume") || word.equals("start") || word.equals("unpause") || word.equals("continue")) return "play";
        return null;
    }

    /**
     * What a whole request asks of the player, where it says so in plain words and says one thing only; null
     * otherwise. A small model calls the player's tool for "Next track" and then picks "play" out of the list: your
     * own words are the better witness of which it was, so {@link PhoneActions#plan} hears them too. "Next" and
     * "back" count only beside what they are about ("next time" and "call me back" are no requests to the player).
     */
    static String mediaSaid(String request) {
        String said = " " + request.toLowerCase(Locale.ROOT).replaceAll("[^a-z]+", " ").trim() + " ";
        String thing = "(track|song|one|video|episode|chapter|tune|title)";
        boolean next = said.matches(".* (skip|next " + thing + ") .*") || said.equals(" next ");
        boolean previous = said.matches(".* (previous|prev|go back|last " + thing + ") .*") || said.equals(" back ");
        if (next != previous) return next ? "next" : "previous";
        if (next) return null;
        if (said.matches(" (what|which|who)( .*)? (playing|song|track|music) .*")) return "now_playing";
        boolean pause = said.matches(".* (pause|stop) .*"), play = said.matches(".* (play|resume|unpause) .*");
        return pause == play ? null : pause ? "pause" : "play";
    }

    static final int VOLUME_UP = -1, VOLUME_DOWN = -2, VOLUME_UNKNOWN = -3;

    /** A volume from 0 to 100, or {@link #VOLUME_UP}, {@link #VOLUME_DOWN}; {@link #VOLUME_UNKNOWN} when it is none of these. */
    static int volumeLevel(String said) {
        String word = said.toLowerCase(Locale.ROOT).replace("%", "").replace("percent", "").trim();
        if (word.isEmpty()) return VOLUME_UNKNOWN;
        try {
            double value = Double.parseDouble(word);
            if (word.contains(".") && value > 0 && value <= 1) value *= 100; // "0.5" for half
            return value < 0 || value > 100 || Double.isNaN(value) ? VOLUME_UNKNOWN : (int) Math.round(value);
        } catch (NumberFormatException ignored) {
            // a word
        }
        if (word.equals("up") || word.contains("loud") || word.startsWith("rais") || word.startsWith("incr") || word.startsWith("high") || word.equals("more")) return VOLUME_UP;
        if (word.equals("down") || word.contains("quiet") || word.startsWith("low") || word.startsWith("decr") || word.startsWith("reduc") || word.contains("soft")
                || word.equals("less")) return VOLUME_DOWN;
        if (word.startsWith("mute") || word.equals("off") || word.equals("silent") || word.equals("zero") || word.equals("min")) return 0;
        if (word.startsWith("max") || word.equals("full")) return 100;
        return word.equals("half") ? 50 : VOLUME_UNKNOWN;
    }

    /** true, "on", "yes", 1 and the like; null when it says neither yes nor no. */
    static Boolean truth(Object value) {
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) return ((Number) value).doubleValue() != 0;
        if (!(value instanceof String)) return null;
        String word = ((String) value).trim().toLowerCase(Locale.ROOT);
        if (word.equals("true") || word.equals("on") || word.equals("yes") || word.equals("1") || word.startsWith("enable")) return true;
        if (word.equals("false") || word.equals("off") || word.equals("no") || word.equals("0") || word.startsWith("disable")) return false;
        return null;
    }

    /**
     * The number as it is dialled and shown: digits with the signs people write between them, or null when it is
     * not a phone number. Letters are not turned into digits: what you are shown is what is dialled.
     */
    static String asNumber(String said) {
        String raw = said == null ? "" : said.trim();
        if (raw.startsWith("tel:") || raw.startsWith("sms:")) raw = raw.substring(4);
        if (raw.length() > 40) return null;
        int digits = 0;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch >= '0' && ch <= '9') digits++;
            else if (!(ch == '+' && i == 0) && " -()./*#".indexOf(ch) < 0) return null;
        }
        return digits >= 2 && digits <= 20 ? raw : null;
    }
}
