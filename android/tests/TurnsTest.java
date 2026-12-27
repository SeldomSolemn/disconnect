package com.seldomsolemn.disconnect;

/**
 * Tries {@link Turns} on this computer, with the messages the voice server sends in the order it sends them:
 * javac -d /tmp/t src/com/seldomsolemn/disconnect/Turns.java tests/TurnsTest.java && java -cp /tmp/t com.seldomsolemn.disconnect.TurnsTest
 */
public final class TurnsTest {
    private static int failures, checks;

    private static void check(boolean ok, String what) {
        checks++;
        if (ok) return;
        failures++;
        System.out.println("FAIL " + what);
    }

    /** A loudspeaker that only remembers what it was told. */
    private static final class Fake implements Turns.Sound {
        boolean paused;
        int drops;

        @Override
        public void pause() {
            paused = true;
        }

        @Override
        public void resume() {
            paused = false;
        }

        @Override
        public void drop() {
            paused = false;
            drops++;
        }
    }

    private static final Fake sound = new Fake();
    private static Turns t;

    /** A call in which you asked something (heard by the ear, so without words) and the first sentence is playing. */
    private static void answering() {
        sound.paused = false;
        sound.drops = 0;
        t = new Turns(sound);
        t.ready();
        t.speechStarted(false, 1000);
        t.speechStopped(3000);
        t.transcript("", true, true, 3050);
        t.audioBegin(1);
        t.audible(1, "One.");
        sound.drops = 0;
    }

    private static String said() {
        StringBuilder out = new StringBuilder();
        for (Turns.Line l : t.lines) {
            out.append(l.who == Turns.Line.MINE ? "me:" : l.who == Turns.Line.MODEL ? "it:" : "!:").append(l.text.isEmpty() ? l.ms + "ms" : l.text).append(l.cut ? "/" : "").append(' ');
        }
        return out.toString().trim();
    }

    public static void main(String[] args) {
        t = new Turns(sound);
        check(t.state() == Turns.CONNECTING, "before ready");
        t.ready();
        check(t.state() == Turns.LISTENING, "ready");

        // warming up: between connecting and listening, and never back once listening
        t = new Turns(sound);
        t.warming();
        check(t.state() == Turns.WARMING, "warming");
        t.warming();
        check(t.state() == Turns.WARMING, "warming again");
        t.ready();
        check(t.state() == Turns.LISTENING, "listening once the microphone is live");
        t.warming();
        check(t.state() == Turns.LISTENING, "warming after ready changes nothing");
        t = new Turns(sound);
        t.ready();
        t.warming();
        check(t.state() == Turns.LISTENING, "ready straight from connecting, then warming: still listening");

        // a plain turn, heard by the ear
        t.speechStarted(false, 1000);
        check(t.state() == Turns.YOU, "you talk");
        t.speechStopped(3000);
        t.transcript("", true, true, 3050);
        check(t.state() == Turns.THINKING && t.thinking(5050) == 2000, "it thinks");
        t.audioBegin(1);
        t.audible(1, "One.");
        check(t.state() == Turns.SPEAKING, "it talks");
        t.drained();
        check(t.state() == Turns.SPEAKING, "a gap between two sentences is still its turn");
        t.audioBegin(1);
        t.audible(1, "Two.");
        t.audioEnd();
        t.replyDone(1, "One. Two.");
        check(t.state() == Turns.SPEAKING, "all sent, not all heard");
        t.drained();
        check(t.state() == Turns.LISTENING, "your turn again");
        check(said().equals("me:2000ms it:One. Two."), said());

        // talked over: silent at once, dropped when the server says so, and what follows is your next turn
        answering();
        t.speechStarted(true, 5000);
        check(sound.paused && sound.drops == 0 && t.state() == Turns.YOU && t.waiting(), "paused at the first word");
        t.audioClear("barge_in");
        t.interrupted(6100);
        check(!sound.paused && sound.drops > 0 && t.state() == Turns.YOU, "dropped");
        t.speechStopped(7000);
        t.transcript("", true, true, 7050);
        check(t.state() == Turns.THINKING, "answers the interruption");
        check(said().equals("me:2000ms it:One./ me:2000ms"), said());

        // a listening sound: paused, then it goes on
        answering();
        t.speechStarted(true, 5000);
        t.speechStopped(5400);
        t.transcript("", true, true, 5450);
        check(sound.paused && t.state() == Turns.YOU, "undecided");
        t.backchannel();
        check(!sound.paused && sound.drops == 0 && t.state() == Turns.SPEAKING, "goes on");
        check(said().equals("me:2000ms it:One."), said());

        // talked over, a pause, and on: still one interruption
        answering();
        t.speechStarted(true, 5000);
        t.speechStopped(5400);
        t.transcript("", true, true, 5450);
        t.speechResumed(5800);
        check(sound.paused && t.state() == Turns.YOU, "still paused after the pause");
        t.audioClear("barge_in");
        t.interrupted(6100);
        t.speechStopped(7000);
        t.transcript("", true, true, 7050);
        check(said().equals("me:2000ms it:One./ me:2000ms"), said());

        // you only paused: the answer to the first half is void, and both halves are one line
        answering();
        t.speechResumed(3500);
        t.audioClear("continued");
        check(t.state() == Turns.YOU && sound.drops > 0, "continued");
        t.speechStopped(5000);
        t.transcript("", true, true, 5050);
        check(t.state() == Turns.THINKING && said().equals("me:4000ms"), said());

        // ... and when the server had not yet said anything about the first half, your line before is left alone
        answering();
        t.audioEnd();
        t.drained();
        t.speechStarted(false, 9000);
        t.speechStopped(9500);
        t.speechResumed(9700);
        t.speechStopped(10000);
        t.transcript("", true, true, 10050);
        check(said().equals("me:2000ms it:One. me:1000ms"), said());

        // the server thinks the reply is over, the phone still has the last of it: a new turn, and silence
        answering();
        t.audioEnd();
        t.speechStarted(false, 5000);
        check(sound.drops > 0 && t.state() == Turns.YOU, "the rest is not played");

        // the server never says what a sound during the reply was
        answering();
        t.speechStarted(true, 5000);
        t.speechStopped(5400);
        t.tick(8000);
        check(sound.paused, "not yet");
        t.tick(8500);
        check(!sound.paused && t.state() == Turns.SPEAKING, "goes on by itself");
        answering();
        t.speechStarted(true, 5000);
        t.speechStopped(5400);
        t.transcript("", true, false, 5450); // the ear took nothing
        check(!sound.paused, "nothing understood");

        // the other input, which writes: words while you talk, and the decision after the last of them
        t = new Turns(sound);
        t.ready();
        t.speechStarted(false, 0);
        t.transcript("what is", false, false, 500);
        check(said().equals("me:what is"), said());
        t.speechStopped(1000);
        t.transcript("What is a river?", true, false, 1200);
        t.audioBegin(1);
        t.audible(1, "Water.");
        t.speechStarted(true, 3000);
        t.speechStopped(3500);
        t.transcript("In French.", true, false, 3700);
        check(said().equals("me:What is a river? it:Water."), "not decided: " + said());
        t.audioClear("barge_in");
        t.interrupted(3701);
        check(said().equals("me:What is a river? it:Water./ me:In French.") && t.state() == Turns.THINKING, said());
        t.audioClear("new_turn");
        check(t.state() == Turns.THINKING, "the old reply goes, the new one is on its way");

        // what is heard is shown the way it was written, and only once it is heard
        t.written(2, "Il pleut, puis ");
        t.written(2, "la rivière monte, (vite). Fin");
        t.audioBegin(2);
        t.audible(2, "Il pleut");
        check(said().endsWith("it:Il pleut,"), said());
        t.audible(2, "puis la rivière monte");
        t.audible(2, "(vite).");
        check(said().endsWith("it:Il pleut, puis la rivière monte, (vite)."), said());
        t.audible(2, "not as written");
        check(said().endsWith("(vite). not as written"), "said without its marks: still shown " + said());

        // a cough that no words came of
        t.audioClear("reset");
        t.speechStarted(false, 9000);
        t.speechStopped(9200);
        t.transcript("", true, false, 9300);
        check(t.state() == Turns.LISTENING, "nothing said, nothing asked");

        // words that did not get to the model: said once, and the call goes on
        t.unheard("gone");
        t.unheard("gone");
        check(t.state() == Turns.LISTENING && said().endsWith("!:gone") && !said().contains("!:gone !:gone"), said());

        // an error ends the turn and not the call; a reply without a sound is still shown
        answering();
        t.drained();
        t.failed("no");
        check(t.state() == Turns.LISTENING && said().endsWith("!:no"), said());
        t.speechStarted(false, 1);
        t.speechStopped(2);
        t.transcript("", true, true, 3);
        t.audioEnd();
        t.replyDone(2, "---");
        check(said().endsWith("it:---") && t.state() == Turns.LISTENING, said());

        System.out.println(failures == 0 ? "all " + checks + " checks passed" : failures + " of " + checks + " failed");
        System.exit(failures == 0 ? 0 : 1);
    }
}
