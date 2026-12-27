package com.seldomsolemn.disconnect;

/** Tries {@link Meant} on this computer: javac, then java com.seldomsolemn.disconnect.MeantTest */
public final class MeantTest {
    private static int failures;

    private static void same(Object got, Object want, String what) {
        if (want == null ? got == null : want.equals(got)) return;
        failures++;
        System.out.println("FAIL " + what + ": " + got + ", wanted " + want);
    }

    private static void media(String said, String want) {
        same(Meant.mediaAction(said), want, "mediaAction(" + said + ")");
    }

    private static void said(String request, String want) {
        same(Meant.mediaSaid(request), want, "mediaSaid(" + request + ")");
    }

    private static void volume(String said, int want) {
        same(Meant.volumeLevel(said), want, "volumeLevel(" + said + ")");
    }

    private static void truth(Object said, Boolean want) {
        same(Meant.truth(said), want, "truth(" + said + ")");
    }

    private static void number(String said, String want) {
        same(Meant.asNumber(said), want, "asNumber(" + said + ")");
    }

    public static void main(String[] args) {
        for (String word : new String[]{"play", "Play", "resume", "start", "unpause", "continue", "play music"}) media(word, "play");
        for (String word : new String[]{"pause", "PAUSE", "stop", "paused", "halt"}) media(word, "pause");
        for (String word : new String[]{"next", "skip", "next_track", "skip track", "forward"}) media(word, "next");
        for (String word : new String[]{"previous", "prev", "previous_track", "back", "last"}) media(word, "previous");
        for (String word : new String[]{"now_playing", "now playing", "what's playing", "status", "current", "playing", "what", "song"}) media(word, "now_playing");
        for (String word : new String[]{"toggle", "play_pause", "playpause"}) media(word, "toggle");
        for (String word : new String[]{"", "   ", "louder", "shuffle", "42"}) media(word, null);

        said("Next track", "next");
        said("Skip this song", "next");
        said("skip", "next");
        said("Play the next song please", "next");
        said("Go back to the previous track", "previous");
        said("Previous song", "previous");
        said("go back", "previous");
        said("Play the last song again", "previous");
        said("Pause the music", "pause");
        said("Stop the music", "pause");
        said("Resume playback", "play");
        said("Play", "play");
        said("What song is this?", "now_playing");
        said("What's playing right now?", "now_playing");
        said("Which track is this", "now_playing");
        // nothing plain, or two things at once: the model's own choice stands
        said("Pause it. Next time ask me first", "pause");
        said("Call me back when the song is over", null);
        said("Skip this one or go back, whichever", null);
        said("Stop, no, play it", null);
        said("I love this song", null);
        said("", null);

        volume("50", 50);
        volume("50%", 50);
        volume(" 30 percent", 30);
        volume("0", 0);
        volume("100", 100);
        volume("0.5", 50);
        volume("1", 1);
        volume("72.6", 73);
        for (String word : new String[]{"up", "louder", "raise", "increase", "higher", "high", "more", "Up"}) volume(word, Meant.VOLUME_UP);
        for (String word : new String[]{"down", "quieter", "lower", "low", "decrease", "reduce", "softer", "less"}) volume(word, Meant.VOLUME_DOWN);
        for (String word : new String[]{"mute", "muted", "off", "silent", "zero", "min"}) volume(word, 0);
        for (String word : new String[]{"max", "maximum", "full"}) volume(word, 100);
        volume("half", 50);
        for (String word : new String[]{"", "101", "-5", "eleven", "NaN", "play"}) volume(word, Meant.VOLUME_UNKNOWN);

        truth(true, true);
        truth(false, false);
        truth(1, true);
        truth(0, false);
        for (String word : new String[]{"true", "on", "On", "yes", "1", "enable", "enabled"}) truth(word, true);
        for (String word : new String[]{"false", "off", "OFF", "no", "0", "disable", "disabled"}) truth(word, false);
        truth("maybe", null);
        truth("", null);
        truth(null, null);

        number("212-555-0134", "212-555-0134");
        number("+1 (212) 555-0134", "+1 (212) 555-0134");
        number("tel:2125550134", "2125550134");
        number(" 911 ", "911");
        number("*67", "*67");
        number("Sam", null);
        number("Sam Lee", null);
        number("1-800-FLOWERS", null); // letters are not turned into digits
        number("5", null);
        number("212+555", null);
        number("", null);
        number(null, null);
        number("123456789012345678901", null);

        System.out.println(failures == 0 ? "ok" : failures + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
