package com.seldomsolemn.disconnect;

import java.util.ArrayList;
import java.util.List;

/**
 * Whose turn it is in a call, and what has been said: made from the messages of the voice server and from what the
 * phone has really played. Nothing of Android in it, so it is tried on the desk machine (tests/TurnsTest.java).
 *
 * The server decides who has the turn. It says at once that you began to talk, and only about a second later
 * whether that was an interruption or a listening sound such as "mm-hm". Here the sound stops at the first of the
 * two: the reply is paused the moment you talk over it, and then either dropped ("audio_clear") or taken up again
 * where it stopped ("backchannel").
 *
 * The transcript has the reply as far as it was heard, sentence by sentence, not as far as it was written.
 */
final class Turns {
    static final int CONNECTING = 0, LISTENING = 1, YOU = 2, THINKING = 3, SPEAKING = 4, WARMING = 5;
    /** You stopped talking and the server has not said what it was: after this long the reply goes on by itself. */
    static final long UNDECIDED_MS = 3000;

    /** The loudspeaker, as far as turns go. */
    interface Sound {
        /** Not another sound for now; what is there and what still comes is kept. */
        void pause();

        void resume();

        /** Everything that was to be played is void, also what is paused. What comes after this is played again. */
        void drop();
    }

    static final class Line {
        static final int MINE = 0, MODEL = 1, NOTICE = 2;
        final int who;
        final long turn;
        /** For MINE: "" when the server hears without writing down; then only {@link #ms} is known. */
        String text;
        long ms;
        /** Where in the text the sentence begins that was heard last. */
        int latest;
        /** The reply was interrupted here. */
        boolean cut;

        Line(int who, long turn, String text) {
            this.who = who;
            this.turn = turn;
            this.text = text;
        }
    }

    private final Sound sound;
    final List<Line> lines = new ArrayList<>();
    /** Goes up with every change of the lines. */
    int version;

    private boolean ready, warming, talking, playing, making;
    private boolean voiced;  // the reply that is being made has begun to be heard
    private boolean over;    // what you are saying began during a reply, and the server has not decided what it is
    private long since, stopped, thinkingSince;
    private String said;     // your last words, kept while it is not decided whether they are a turn
    private boolean heard;   // ... and there was something to answer in them
    private Line partial;    // your words while you say them
    private Line current;    // the line of what you are saying, once it has one: you may go on after a pause
    private long spokenTurn = -1; // the newest turn that had anything to play
    private final StringBuilder written = new StringBuilder(); // the newest reply, as far as the model has written it
    private long writtenTurn = -1;
    private int read; // how much of it has been heard

    Turns(Sound sound) {
        this.sound = sound;
    }

    int state() {
        if (!ready) return warming ? WARMING : CONNECTING;
        if (talking || over) return YOU;
        if (speaking()) return SPEAKING;
        return making ? THINKING : LISTENING;
    }

    /** Also in the short gap between two sentences of a reply. */
    private boolean speaking() {
        return playing || making && voiced;
    }

    /** You are talking over a reply, which waits. */
    boolean waiting() {
        return over && speaking();
    }

    /** How long the model has been thinking about this turn; 0 when it is not. */
    long thinking(long now) {
        return state() == THINKING ? now - thinkingSince : 0;
    }

    /** The server is up, or will be soon, but the call cannot hear you yet: the model is being started or woken, or
     *  the phone's microphone is still coming up. Nothing once the call is ready. */
    void warming() {
        if (!ready) warming = true;
    }

    /** The microphone is capturing and what it hears reaches the server: only now is it "Listening". */
    void ready() {
        ready = true;
    }

    // ---- what you do ---------------------------------------------------------------------------------
    void speechStarted(boolean duringReply, long now) {
        settle(); // whatever was undecided before is over
        talking = true;
        since = now;
        said = null;
        current = null;
        if (duringReply) {
            over = true;
            sound.pause();
        } else {
            // For the server the reply has been heard to its end, so this is a new turn whatever it is. What the
            // phone still has of the reply (it plays a little behind) is not wanted any more.
            making = false;
            cut();
        }
    }

    void speechResumed(long now) {
        talking = true;
        if (over) return; // still talking over the reply, which is paused already
        // you had not finished: the server drops the answer to the first part and hears the whole as one
        making = false;
    }

    void speechStopped(long now) {
        talking = false;
        stopped = now;
    }

    /** @param sound the server has your voice itself, whether or not there are words of it */
    void transcript(String text, boolean last, boolean sound, long now) {
        if (!last) {
            if (text.isEmpty() || over) return;
            if (partial == null) partial = mine();
            partial.text = text;
            version++;
            return;
        }
        heard = sound || !text.isEmpty();
        said = text;
        if (over) {
            if (!heard) settle(); // nothing was understood, and the server says no more about it
            return;
        }
        if (heard) {
            commit(now);
        } else if (partial != null) {
            lines.remove(partial);
            partial = null;
            version++;
        }
    }

    /** It was a listening sound: the reply goes on where it stopped. */
    void backchannel() {
        settle();
    }

    /** You have the turn; the server has dropped the reply. */
    void interrupted(long now) {
        cut();
        boolean had = over;
        over = false;
        // when the words came first and the decision after them, no more is said about them
        if (had && said != null && heard) commit(now);
    }

    private void settle() {
        if (!over) return;
        over = false;
        said = null;
        sound.resume();
    }

    private Line mine() {
        if (current != null) return current;
        Line line = new Line(Line.MINE, -1, "");
        lines.add(line);
        return line;
    }

    /** What you said is a turn: the model answers now. */
    private void commit(long now) {
        Line line = partial != null ? partial : mine();
        line.text = said;
        line.ms = Math.max(0, stopped - since);
        current = line;
        partial = null;
        said = null;
        making = true;
        voiced = false;
        thinkingSince = now;
        version++;
    }

    // ---- what the model does -------------------------------------------------------------------------
    void audioClear(String why) {
        if ("continued".equals(why)) {
            // the answer to half a sentence: nothing of it counts
            Line last = lines.isEmpty() ? null : lines.get(lines.size() - 1);
            if (last != null && last.who == Line.MODEL) {
                lines.remove(last);
                version++;
            }
            drop();
        } else {
            cut();
        }
        if (!"new_turn".equals(why)) making = false; // that one comes after your words, when the next answer is on its way
    }

    /** More of the reply as the model writes it. It is ahead of the voice, so it is kept back until it is heard. */
    void written(long turn, String text) {
        if (turn != writtenTurn) {
            writtenTurn = turn;
            written.setLength(0);
            read = 0;
        }
        written.append(text);
    }

    /** The voice gets its sentences without the comma they end in: they are shown as the model wrote them. */
    private String asWritten(long turn, String text) {
        int at = turn == writtenTurn ? written.indexOf(text, read) : -1;
        if (at < 0) return text;
        read = at + text.length();
        while (read < written.length() && ",;:.!?…)\"”’".indexOf(written.charAt(read)) >= 0) read++;
        return written.substring(at, read);
    }

    /** The first bytes of a sentence are here. */
    void audioBegin(long turn) {
        playing = true;
        spokenTurn = Math.max(spokenTurn, turn);
    }

    /** A sentence has begun to be heard. {@code text}: "" for a sound without words. */
    void audible(long turn, String text) {
        if (text.isEmpty()) return;
        voiced = true;
        text = asWritten(turn, text);
        Line last = lines.isEmpty() ? null : lines.get(lines.size() - 1);
        if (last != null && last.who == Line.MODEL && last.turn == turn) {
            last.latest = last.text.length() + 1;
            last.text += " " + text;
        } else lines.add(new Line(Line.MODEL, turn, text));
        version++;
    }

    /** All that was to be played has been heard. */
    void drained() {
        playing = false;
    }

    /** The whole reply has been sent. */
    void audioEnd() {
        making = false;
    }

    void replyDone(long turn, String text) {
        making = false;
        if (spokenTurn >= turn || text.isEmpty()) return;
        lines.add(new Line(Line.MODEL, turn, text)); // it had words, but none that could be spoken
        version++;
    }

    /** Something went wrong with this turn; the call goes on. */
    void failed(String notice) {
        making = false;
        settle();
        lines.add(new Line(Line.NOTICE, -1, notice));
        version++;
    }

    /** What you said did not get to the model. Said once, however often it happens in a row. */
    void unheard(String notice) {
        Line last = lines.isEmpty() ? null : lines.get(lines.size() - 1);
        if (last != null && last.who == Line.NOTICE && last.text.equals(notice)) return;
        lines.add(new Line(Line.NOTICE, -1, notice));
        version++;
    }

    /** Call this now and then: a reply never stays paused because the server forgot to say why. */
    void tick(long now) {
        if (over && !talking && now - stopped > UNDECIDED_MS) settle();
    }

    private void cut() {
        Line last = lines.isEmpty() ? null : lines.get(lines.size() - 1);
        if (speaking() && last != null && last.who == Line.MODEL) {
            last.cut = true;
            version++;
        }
        drop();
    }

    private void drop() {
        playing = voiced = false;
        sound.drop();
    }
}
