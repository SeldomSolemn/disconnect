"""Turn-taking with the turn model (duplex/turn.py, duplex/turn_model.py).

Three kinds of tests:
  - the rules, with scores that the test makes up: they need no model file and always run;
  - the NumPy model against scores the model's own PyTorch code gave for the same sound (fixtures/turn/reference.json);
  - the rules with the real model on speech clips (fixtures/turn/*.wav).
The last two need the weights file (python3 -m duplex turn fetch) and are skipped without it.

The clips are synthetic speech (Phonon, the voices of the app), cut to the speech: sentences ("say_"), beginnings that
trail off ("pause_"), listening sounds ("listen_") and interruptions ("interrupt_").

    python3 -m unittest tests.test_duplex_turn -v
"""

import asyncio
import json
import os
import sys
import tempfile
import unittest
import wave
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT))

from duplex import turn  # noqa: E402
from duplex.inputs import EarInput, Endpointer  # noqa: E402
from duplex.session import Session  # noqa: E402
from duplex.turn import TurnConfig, TurnEndpointer  # noqa: E402
from duplex.turn_model import FRAME, OUTPUTS, STEP, TURN_MODEL, TurnModel, load_turn_model  # noqa: E402

FIXTURES = ROOT / "tests" / "fixtures" / "turn"
HAVE_MODEL = os.path.exists(TURN_MODEL)
NEEDS_MODEL = unittest.skipUnless(HAVE_MODEL, "the turn model's weights file is not here (python3 -m duplex turn fetch)")
_model = None


def model():
    global _model
    if _model is None:
        _model = TurnModel()
    return _model


def clip(name):
    with wave.open(str(FIXTURES / f"{name}.wav")) as w:
        return w.readframes(w.getnframes())


def silence(ms):
    return b"\0" * (ms * 32)


# ---- the rules, with made-up scores --------------------------------------------------------------------------

class FakeStream:
    """Gives the scores a test sets, one frame of them for every 20 ms fed."""

    def __init__(self):
        self.fed = 0
        self.done = 0
        self.eot = 0.0
        self.int = 0.0
        self.asked = 0

    def _values(self):
        return {"vad": 0.0, "eot": self.eot, "eot_rest": 0.0, "int": 0.0, "int_rest": self.int}

    def feed(self, pcm, rest=0.0):
        self.fed += len(pcm) // 2
        out = []
        while self.done + FRAME <= self.fed:
            self.done += FRAME
            out.append(self._values())
        return out

    def now(self, rest=0.0):
        self.asked += 1
        return self._values()

    def reset(self):
        pass


def rules(playing=False, **cfg):
    d = dict(EarInput.DEFAULTS["silero"])
    state = {"playing": playing}
    stream = FakeStream()
    ep = TurnEndpointer(32, 0.5, 0.35, pre_roll_bytes=10240, chunk_bytes=10240, stream=stream,
                        cfg=TurnConfig(**cfg), playing=lambda: state["playing"], **d)
    return ep, stream, state


def feed(ep, levels):
    """One 32 ms frame per level. Returns [(time after the frame, event), ...]."""
    out = []
    for level in levels:
        for act in ep.frame(b"\1\0" * 512, level):
            if act[0] == "event":
                out.append((round(ep.t_ms), act[1]))
    return out


def kinds(evs):
    return [e["type"] for _, e in evs]


def when(evs, kind):
    return [t for t, e in evs if e["type"] == kind]


SPEECH_2S = [0.9] * 63          # 2016 ms: long enough to hold the floor
MIN_SILENCE = EarInput.DEFAULTS["silero"]["min_silence_ms"]


class EndOfTurnRuleTest(unittest.TestCase):
    def test_a_finished_turn_stops_after_the_short_silence(self):
        ep, stream, _ = rules()
        stream.eot = 0.9
        evs = feed(ep, SPEECH_2S + [0.0] * 60)
        self.assertEqual(when(evs, "speech_stopped"), [2016 + MIN_SILENCE])

    def test_an_unfinished_turn_is_waited_for_and_no_longer_than_wait_ms(self):
        ep, stream, _ = rules(wait_ms=1600)
        stream.eot = 0.0
        evs = feed(ep, SPEECH_2S + [0.0] * 80)
        self.assertEqual(when(evs, "speech_stopped"), [2016 + 1600])

    def test_the_wait_shrinks_as_the_score_rises(self):
        waits = []
        for score in (0.0, 0.09, 0.18, 0.27, 0.36):
            ep, stream, _ = rules(eot=0.36, wait_ms=1600)
            stream.eot = score
            waits.append(when(feed(ep, SPEECH_2S + [0.0] * 80), "speech_stopped")[0] - 2016)
        self.assertEqual(waits, sorted(waits, reverse=True))
        self.assertEqual(waits[0], 1600)
        self.assertEqual(waits[-1], MIN_SILENCE)
        self.assertTrue(700 < waits[2] < 1000, waits)       # half the score: about half the way

    def test_the_highest_score_of_the_pause_counts(self):
        ep, stream, _ = rules(wait_ms=1600)
        stream.eot = 0.0
        evs = feed(ep, SPEECH_2S + [0.0] * 10)             # 320 ms into the pause, nothing yet
        self.assertEqual(when(evs, "speech_stopped"), [])
        stream.eot = 0.5
        evs = feed(ep, [0.0] * 3)
        stream.eot = 0.0                                     # sinks again: the model's memory holds only silence
        evs += feed(ep, [0.0] * 3)
        self.assertEqual(len(when(evs, "speech_stopped")), 1)

    def test_a_caller_who_goes_on_within_the_wait_was_never_stopped(self):
        ep, stream, _ = rules(wait_ms=1600)
        stream.eot = 0.02
        evs = feed(ep, SPEECH_2S + [0.0] * 40 + [0.9] * 30)   # a 1280 ms pause for thought
        self.assertEqual(kinds(evs), ["speech_started", "speech_long"])
        stream.eot = 0.9
        evs = feed(ep, [0.0] * 10)
        self.assertEqual(kinds(evs), ["speech_stopped"])

    def test_a_short_utterance_is_not_asked_about(self):
        # "yes": the model's score means something only for a speaker who has held the floor (floor_ms)
        ep, stream, _ = rules()
        stream.eot = 0.0
        evs = feed(ep, [0.9] * 15 + [0.0] * 60)             # 480 ms of speech
        self.assertEqual(when(evs, "speech_stopped"), [480 + MIN_SILENCE])
        self.assertEqual(stream.asked, 0)

    def test_the_score_is_asked_for_only_in_a_pause_and_not_at_every_frame(self):
        ep, stream, _ = rules(wait_ms=1600)
        stream.eot = 0.0
        feed(ep, SPEECH_2S)
        self.assertEqual(stream.asked, 0)
        feed(ep, [0.0] * 50)                                 # 1600 ms of silence
        self.assertTrue(10 <= stream.asked <= 1600 // 60 + 1, stream.asked)


class InterruptionRuleTest(unittest.TestCase):
    def test_a_high_score_while_the_reply_plays_interrupts_at_once(self):
        ep, stream, _ = rules(playing=True)
        stream.int = 0.9
        evs = feed(ep, [0.0] * 10 + [0.9] * 12)
        self.assertEqual(kinds(evs), ["speech_started", "speech_interrupt"])
        self.assertLess(when(evs, "speech_interrupt")[0], 320 + 1100)     # before the barge-in time
        self.assertEqual(kinds(feed(ep, [0.9] * 20)), [])                  # once

    def test_a_low_score_leaves_it_to_the_barge_in_time(self):
        ep, stream, _ = rules(playing=True)
        stream.int = 0.3
        evs = feed(ep, [0.0] * 10 + [0.9] * 60)
        self.assertEqual(kinds(evs), ["speech_started", "speech_long"])
        self.assertEqual(when(evs, "speech_long"), [320 + 1120])

    def test_nothing_is_judged_when_no_reply_is_playing(self):
        ep, stream, _ = rules(playing=False)
        stream.int = 0.99
        self.assertNotIn("speech_interrupt", kinds(feed(ep, [0.0] * 10 + [0.9] * 60)))

    def test_only_the_beginning_of_the_speech_is_judged(self):
        ep, stream, _ = rules(playing=True, int_window_ms=1000)
        stream.int = 0.1
        evs = feed(ep, [0.0] * 10 + [0.9] * 40)             # 1280 ms of speech with a low score
        stream.int = 0.99
        evs += feed(ep, [0.9] * 20)
        self.assertNotIn("speech_interrupt", kinds(evs))

    def test_speech_that_goes_on_after_a_stop_is_judged_anew(self):
        ep, stream, _ = rules(playing=True)
        stream.int = 0.1
        evs = feed(ep, [0.0] * 10 + [0.9] * 12 + [0.0] * 12)    # "wait" ... a stop, the stream is held open
        self.assertEqual(kinds(evs), ["speech_started", "speech_stopped"])
        stream.int = 0.9
        evs = feed(ep, [0.9] * 10)                               # "... stop, that is wrong"
        self.assertEqual(kinds(evs)[:2], ["speech_resumed", "speech_interrupt"])

    def test_listening_sounds_may_go_on_longer_when_asked_to(self):
        ep, stream, _ = rules(playing=True, int_low=0.45, barge_ms=2200)
        stream.int = 0.2
        evs = feed(ep, [0.0] * 10 + [0.9] * 80)
        self.assertEqual(when(evs, "speech_long"), [320 + 2208])
        # ... and speech that scores above int_low is cut at the usual time
        ep, stream, _ = rules(playing=True, int_low=0.45, barge_ms=2200)
        stream.int = 0.6
        self.assertEqual(when(feed(ep, [0.0] * 10 + [0.9] * 80), "speech_long"), [320 + 1120])


class SettingsTest(unittest.TestCase):
    def test_numbers_of_a_start_message_change_the_settings(self):
        cfg = TurnConfig().with_overrides({"turn_eot": 0.5, "turn_wait_ms": 900.0, "turn_int": True, "turn_x": 1})
        self.assertEqual((cfg.eot, cfg.wait_ms, cfg.int), (0.5, 900, TurnConfig().int))
        self.assertIsInstance(cfg.wait_ms, int)

    def test_without_a_model_the_ear_gets_nothing(self):
        self.assertEqual(turn.stage_kw(None, {"config": TurnConfig()}, {}), {})
        self.assertEqual(turn.describe(None, None), {"model": None})

    def test_a_call_can_turn_it_off_or_change_it(self):
        fake = object()
        self.assertEqual(turn.stage_kw(fake, None, {"turn": False}), {})
        kw = turn.stage_kw(fake, {"config": TurnConfig(eot=0.4)}, {"turn_wait_ms": 1200})
        self.assertIs(kw["turn"], fake)
        self.assertEqual((kw["turn_cfg"].eot, kw["turn_cfg"].wait_ms), (0.4, 1200))

    def test_a_missing_file_means_the_pause_rule_not_an_error(self):
        lines = []
        self.assertIsNone(load_turn_model("/nonexistent/turn.safetensors", lines.append))
        self.assertIn("not used", lines[0])
        self.assertIsNone(turn.load({"model": "off"}, lines.append))

    def test_a_file_that_is_named_must_be_there(self):
        with self.assertRaises(RuntimeError):
            turn.load({"model": "/nonexistent/turn.safetensors"}, lambda line: None)


class EarInputFallbackTest(unittest.IsolatedAsyncioTestCase):
    async def test_without_a_model_the_ear_input_is_the_one_it_was(self):
        stage = EarInput(lambda ev: None)
        self.assertIs(type(stage.ep), Endpointer)
        self.assertIsNone(stage.describe()["turn"])

    async def test_with_a_model_it_asks_it_and_says_so(self):
        class FakeModel:
            def stream(self):
                return FakeStream()

        stage = EarInput(lambda ev: None, turn=FakeModel(), turn_cfg=TurnConfig(wait_ms=1234))
        self.assertIsInstance(stage.ep, TurnEndpointer)
        self.assertEqual(stage.describe()["turn"]["wait_ms"], 1234)
        self.assertFalse(stage.ep.playing())
        stage.playing = lambda: True                      # what the session sets
        self.assertTrue(stage.ep.playing())


# ---- the session ---------------------------------------------------------------------------------------------

class FakeStage:
    name = "ear"
    rate = 16000
    fed_ms = 0.0
    playing = None

    async def start(self):
        pass

    async def feed(self, pcm):
        pass

    async def close(self):
        pass

    async def delete_stream(self, sid):
        pass


class FakeLLM:
    def __init__(self):
        self.requests = 0

    async def stream(self, messages, on_first=None, on_reason=None, stats=None):
        self.requests += 1
        await asyncio.sleep(0.03)
        for piece in ("One sentence. ", "Two sentences. ", "Three sentences."):
            yield piece
            await asyncio.sleep(0.2)


class FakeTTS:
    name = "fake"
    rate = 24000
    voice = "x"

    async def synth(self, text):
        return b"\0" * 48000 * 2

    def cancel(self):
        pass


class SessionTurnTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.sent = []
        self.stage = FakeStage()
        self.llm = FakeLLM()

        async def send_json(obj):
            self.sent.append(obj)

        async def send_audio(pcm):
            pass

        self.s = Session(send_json, send_audio, lambda cb: self.stage, FakeTTS(), self.llm)
        await self.s.start()

    async def asyncTearDown(self):
        await self.s.close()

    async def ev(self, **ev):
        self.s.on_input(ev)
        await asyncio.sleep(0.01)

    async def first_turn(self):
        await self.ev(type="speech_started", item="ear_1", audio_ms=0)
        await self.ev(type="speech_stopped", item="ear_1", audio_ms=600)
        await self.ev(type="final", text="", item="ear_1", audio_stream="aud_1", open=True, stop=1, speech_ms=600)
        await asyncio.sleep(0.15)
        await self.ev(type="sealed", item="ear_1", audio_stream="aud_1")

    async def test_the_stage_is_told_when_the_reply_plays(self):
        self.assertFalse(self.stage.playing())
        await self.first_turn()
        self.assertTrue(self.stage.playing())

    async def test_the_turn_model_stops_a_reply_before_the_barge_in_time(self):
        await self.first_turn()
        await self.ev(type="speech_started", item="ear_2", audio_ms=3000)
        await self.ev(type="speech_interrupt", item="ear_2", score=0.9, speech_ms=400)
        cut = [m for m in self.sent if m["type"] == "interrupted"]
        self.assertEqual([m["by"] for m in cut], ["turn_model"])
        self.assertIn({"type": "audio_clear", "why": "barge_in"}, self.sent)
        await self.ev(type="speech_long", item="ear_2", speech_ms=1120)          # nothing more to decide
        self.assertEqual(len([m for m in self.sent if m["type"] == "interrupted"]), 1)
        await self.ev(type="speech_stopped", item="ear_2", audio_ms=4500)
        await self.ev(type="final", text="", item="ear_2", audio_stream="aud_2", open=True, stop=1, speech_ms=1500)
        await asyncio.sleep(0.1)
        self.assertEqual(self.llm.requests, 2)                                    # the interruption is the new turn

    async def test_it_changes_nothing_when_no_reply_is_under_way(self):
        await self.ev(type="speech_started", item="ear_1", audio_ms=0)
        await self.ev(type="speech_interrupt", item="ear_1", score=0.9, speech_ms=400)
        self.assertNotIn("interrupted", [m["type"] for m in self.sent])


# ---- the model -----------------------------------------------------------------------------------------------

@NEEDS_MODEL
class ModelTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        with open(FIXTURES / "reference.json") as f:
            cls.ref = json.load(f)
        s = cls.ref["silence_ms"]
        pcm = b"".join(silence(ms) + (clip(name) if name else b"")
                       for ms, name in zip(s, cls.ref["clips"] + [None]))
        cls.pcm = pcm[:len(pcm) // (STEP * 2) * STEP * 2]

    def scores(self, pieces, playing):
        stream = model().stream()
        out, at = [], 0
        while at < len(self.pcm):
            n = pieces[len(out) % len(pieces)] if isinstance(pieces, list) else pieces
            frame = len(out)
            rest = 1.0 if playing and frame >= self.ref["playing_from_frame"] else 0.0
            out.extend(stream.feed(self.pcm[at:at + n], rest))
            at += n
        return out

    def test_it_is_the_model_the_card_describes(self):
        self.assertEqual(model().parameters, 5369033)

    def test_the_scores_are_those_of_the_models_own_code(self):
        ref = self.ref
        self.assertEqual(len(self.pcm) // (FRAME * 2), ref["frames"])
        single, with_rest = self.scores(STEP * 2, False), self.scores(STEP * 2, True)
        for key, got in (("vad", single), ("eot", single), ("int", single), ("eot_rest", with_rest),
                         ("int_rest", with_rest)):
            mine = [f[key] for f in got][::ref["every"]]
            self.assertEqual(len(mine), len(ref[key]))
            worst = max(abs(a - b) for a, b in zip(mine, ref[key]))
            self.assertLess(worst, 2e-3, key)
            self.assertGreater(max(ref[key]) - min(ref[key]), 0.5, key)      # the clip moves every output

    def test_pieces_of_any_size_give_what_steps_give(self):
        whole = self.scores(STEP * 2, False)
        odd = self.scores([640, 1024, 6, 9000, 2], False)
        self.assertEqual(len(whole), len(odd))
        self.assertLess(max(abs(a[k] - b[k]) for a, b in zip(whole, odd) for k in OUTPUTS), 1e-6)

    def test_the_score_of_now_is_the_one_the_full_step_gives_later(self):
        whole = self.scores(STEP * 2, False)
        stream = model().stream()
        cut = 7 * STEP * 2 + 5 * FRAME * 2 + 100        # in the middle of a step, in the speech
        stream.feed(self.pcm[:cut])
        now = stream.now()
        later = whole[7 * (STEP // FRAME) + 4]           # the fifth frame of the eighth step
        for k in OUTPUTS:
            self.assertAlmostEqual(now[k], later[k], delta=0.05, msg=k)
        self.assertEqual(stream.fed, cut // 2)           # asking changed nothing
        rest = stream.feed(self.pcm[cut:])
        self.assertLess(abs(rest[-1]["eot"] - whole[-1]["eot"]), 1e-6)

    def test_a_file_that_is_not_the_pinned_one_is_refused(self):
        with tempfile.TemporaryDirectory() as d:
            other = os.path.join(d, "turn-1-mini-v2.safetensors")
            with open(TURN_MODEL, "rb") as f, open(other, "wb") as g:
                data = bytearray(f.read())
                data[-1] ^= 1
                g.write(data)
            import duplex.turn_model as tm
            saved = tm.TURN_MODEL
            tm.TURN_MODEL = other
            try:
                with self.assertRaisesRegex(RuntimeError, "not the pinned file"):
                    TurnModel()
            finally:
                tm.TURN_MODEL = saved


# ---- the real model on speech --------------------------------------------------------------------------------

def hear(pcm, with_model, playing=False, **cfg):
    """The events of a sound by the ear input's own rule, or with the turn model. [(ms, type), ...]"""
    from duplex.vad import SileroVad
    vad = SileroVad()
    d = dict(EarInput.DEFAULTS["silero"])
    if with_model:
        ep = TurnEndpointer(vad.frame_ms, vad.on, vad.off, pre_roll_bytes=10240, stream=model().stream(),
                            cfg=TurnConfig(**cfg), playing=lambda: playing, **d)
    else:
        ep = Endpointer(vad.frame_ms, vad.on, vad.off, pre_roll_bytes=10240, **d)
    out = []
    for frame, level in vad.feed(pcm):
        for act in ep.frame(frame, level):
            if act[0] == "event":
                out.append((round(ep.t_ms), act[1]["type"]))
    return out, ep


def times(evs, kind):
    return [t for t, k in evs if k == kind]


@NEEDS_MODEL
class SpeechTest(unittest.TestCase):
    PAUSES = (("pause_um", "say_beach"), ("pause_for", "say_timer"), ("pause_because", "say_recipe"))

    def test_a_pause_for_thought_does_not_end_the_turn(self):
        # "I was thinking that maybe we could, um, ... (one second) ... go to the beach on Saturday ..."
        for first, rest in self.PAUSES:
            with self.subTest(first=first):
                pcm = silence(500) + clip(first)
                first_end = len(pcm) // 32
                pcm += silence(1000) + clip(rest)
                end = len(pcm) // 32
                pcm += silence(2500)
                old, _ = hear(pcm, False)
                new, _ = hear(pcm, True)
                # the pause rule alone: a stop in the pause (a reply begins there), and the rest is another utterance
                self.assertEqual(len(times(old, "speech_started")), 2)
                self.assertTrue(first_end < times(old, "speech_stopped")[0] < first_end + 400)
                # with the model: one utterance, and its only stop is after the end
                self.assertEqual(len(times(new, "speech_started")), 1)
                self.assertEqual(times(new, "speech_resumed"), [])
                stops = times(new, "speech_stopped")
                self.assertEqual(len(stops), 1)
                self.assertTrue(end < stops[0] <= end + 1700, (end, stops))

    def test_a_shorter_pause_does_not_start_a_reply_that_is_then_dropped(self):
        for first, rest in self.PAUSES:
            with self.subTest(first=first):
                pcm = silence(500) + clip(first) + silence(500) + clip(rest) + silence(2500)
                old, _ = hear(pcm, False)
                new, _ = hear(pcm, True)
                self.assertEqual(len(times(old, "speech_stopped")), 2)       # a reply began in the pause
                self.assertEqual(len(times(old, "speech_resumed")), 1)       # ... and was dropped
                self.assertEqual(len(times(new, "speech_stopped")), 1)
                self.assertEqual(times(new, "speech_resumed"), [])

    def test_a_finished_sentence_is_answered_about_as_fast_as_before(self):
        for name, slack in (("say_beach", 64), ("say_recipe", 64), ("say_timer", 160), ("say_weather", 256)):
            with self.subTest(name=name):
                pcm = silence(500) + clip(name) + silence(3000)
                old, _ = hear(pcm, False)
                new, _ = hear(pcm, True)
                self.assertLessEqual(times(new, "speech_stopped")[-1], times(old, "speech_stopped")[-1] + slack)

    def test_a_short_answer_is_not_held_back(self):
        for name in ("listen_yeah", "listen_okay", "interrupt_wait"):
            with self.subTest(name=name):
                pcm = silence(500) + clip(name) + silence(2500)
                self.assertEqual(hear(pcm, True)[0], hear(pcm, False)[0])

    def test_listening_sounds_during_a_reply_do_not_interrupt(self):
        for name in ("listen_yeah", "listen_uhhuh", "listen_okay", "listen_right", "listen_gotit", "listen_run"):
            with self.subTest(name=name):
                evs, ep = hear(silence(2000) + clip(name) + silence(2500), True, playing=True)
                self.assertEqual(times(evs, "speech_interrupt"), [])
                self.assertLess(ep.int_peak, 0.5)

    def test_single_listening_sounds_never_reach_the_barge_in_time(self):
        for name in ("listen_yeah", "listen_uhhuh", "listen_okay", "listen_right", "listen_gotit"):
            with self.subTest(name=name):
                evs, _ = hear(silence(2000) + clip(name) + silence(2500), True, playing=True)
                self.assertEqual(times(evs, "speech_long"), [])

    def test_an_interruption_is_heard_before_the_barge_in_time(self):
        # "Wait, what did you just say about the lamp?"
        evs, _ = hear(silence(2000) + clip("interrupt_what") + silence(2500), True, playing=True)
        start = times(evs, "speech_started")[0]
        cut = times(evs, "speech_interrupt")
        self.assertEqual(len(cut), 1)
        self.assertLess(cut[0], times(evs, "speech_long")[0])
        self.assertLess(cut[0] - start, 1000)
        # "Sorry, but what time does it open on Sunday?": heard as well, here not before the barge-in time
        evs, _ = hear(silence(2000) + clip("interrupt_sunday") + silence(2500), True, playing=True)
        self.assertEqual(len(times(evs, "speech_interrupt")), 1)

    def test_an_interruption_the_model_does_not_hear_goes_by_the_barge_in_time_as_before(self):
        # "Stop, stop, that's enough." scores low; with the defaults nothing is taken away from the old rule
        for name in ("interrupt_stop", "interrupt_wait"):
            with self.subTest(name=name):
                pcm = silence(2000) + clip(name) + silence(2500)
                old, _ = hear(pcm, False)
                new, _ = hear(pcm, True, playing=True)
                self.assertEqual(times(new, "speech_interrupt"), [])
                self.assertEqual(len(times(new, "speech_long")), len(times(old, "speech_long")))
                for was, now in zip(times(old, "speech_long"), times(new, "speech_long")):
                    self.assertLessEqual(now, was)

    def test_a_run_of_listening_sounds_can_be_let_through_when_asked_to(self):
        # "Mm-hmm. Yeah. Uh-huh." goes on past the barge-in time: by the pause rule it interrupts
        pcm = silence(2000) + clip("listen_run") + silence(2500)
        old = times(hear(pcm, False)[0], "speech_long")
        self.assertEqual(len(old), 1)
        self.assertEqual(times(hear(pcm, True, playing=True)[0], "speech_long"), old)           # the default: the same
        late = times(hear(pcm, True, playing=True, int_low=0.45, barge_ms=2200)[0], "speech_long")
        self.assertGreaterEqual(late[0], old[0] + 1000)                                         # held off to barge_ms
        self.assertEqual(times(hear(pcm, True, playing=True, int_low=0.45, barge_ms=2600)[0], "speech_long"), [])


# ---- the whole way: sound into the ear input, a session, requests to the reply model -------------------------

@NEEDS_MODEL
class CallTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        from aiohttp import web
        sys.path.insert(0, str(ROOT / "tests"))
        from test_duplex_ear import FakeEar
        self.ear = FakeEar()
        self.runner = web.AppRunner(self.ear.app())
        await self.runner.setup()
        site = web.TCPSite(self.runner, "127.0.0.1", 0)
        await site.start()
        self.url = f"http://127.0.0.1:{site._server.sockets[0].getsockname()[1]}"

    async def asyncTearDown(self):
        await self.runner.cleanup()

    async def call(self, pcm, **stage_kw):
        """Feed a sound to a session with the ear input; returns (messages sent, requests to the reply model)."""
        sent, llm = [], FakeLLM()

        async def send_json(obj):
            sent.append(obj)

        async def send_audio(pcm):
            pass

        s = Session(send_json, send_audio, lambda cb: EarInput(cb, llm_url=self.url, **stage_kw), FakeTTS(), llm)
        await s.start()
        for i in range(0, len(pcm), 640):
            await s.feed(pcm[i:i + 640])
            if i % 6400 == 0:
                await asyncio.sleep(0.005)      # let the events and the requests to the ear through
        await asyncio.sleep(0.3)
        await s.close()
        return sent, llm.requests

    async def test_a_pause_for_thought_is_one_turn_and_one_request(self):
        pcm = silence(500) + clip("pause_um") + silence(1000) + clip("say_beach") + silence(2500)
        sent, requests = await self.call(pcm, **turn.stage_kw(model(), None, {}))
        self.assertEqual(next(m for m in sent if m["type"] == "ready")["detector"]["turn"]["eot"], TurnConfig().eot)
        self.assertEqual(requests, 1)
        self.assertEqual([m["type"] for m in sent].count("speech_stopped"), 1)
        self.assertNotIn("audio_clear", [m["type"] for m in sent])
        # the pause rule alone answers the first half, and drops that reply when the caller goes on
        sent, requests = await self.call(pcm)
        self.assertIsNone(next(m for m in sent if m["type"] == "ready")["detector"]["turn"])
        self.assertGreaterEqual(requests, 2)
        self.assertIn("audio_clear", [m["type"] for m in sent])


if __name__ == "__main__":
    unittest.main()
