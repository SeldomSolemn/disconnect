"""The ear input of the duplex voice loop: the voice detectors, where an utterance stops and goes on, and what
the session does with speech that pauses.

Nothing is downloaded and no model server is needed: Silero VAD runs from the file in duplex/models/, the ear is
a stand-in HTTP server inside the test, and the reply model and the voice are stand-ins.

    python3 -m unittest tests.test_duplex_ear -v
"""

import asyncio
import math
import struct
import sys
import unittest
import wave
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from aiohttp import web  # noqa: E402

from duplex.inputs import EarInput, Endpointer  # noqa: E402
from duplex.session import Session  # noqa: E402
from duplex.vad import RmsVad, make_vad  # noqa: E402

try:
    import numpy as np
except ImportError:                      # the rms detector and the rest work without NumPy
    np = None


def filler_16k(name):
    """A filler clip of the repo (24 kHz) as 16 kHz PCM, by linear interpolation."""
    with wave.open(str(ROOT / "duplex" / "fillers" / name)) as w:
        a = np.frombuffer(w.readframes(w.getnframes()), "<i2").astype(np.float32)
    t = np.arange(0, len(a) - 1, 1.5)
    return np.interp(t, np.arange(len(a)), a).astype("<i2").tobytes()


def regions(probs, on, off, n_samples):
    out, start = [], None
    for i, p in enumerate(probs):
        if start is None and p >= on:
            start = i * 512
        elif start is not None and p < off:
            out.append([start, i * 512])
            start = None
    if start is not None:
        out.append([start, n_samples])
    return out


@unittest.skipIf(np is None, "NumPy is not installed")
class SileroTest(unittest.TestCase):
    """The NumPy port gives the regions speech.cpp 0.20.0 gives for the same file and sound (`speech vad` with
    --min-speech-duration-ms 0 --min-silence-duration-ms 0 --speech-pad-ms 0; checked when these values were
    written, at the thresholds 0.3, 0.5 and 0.7, and on 33 more clips at five thresholds)."""

    EXPECTED = {
        "hmm_let_me_think.wav": ([[2560, 10240], [16384, 26112]], [0.132, 0.842, 0.805, 0.036, 0.013, 0.999, 1.0]),
        "let_me_see.wav": ([[2048, 12800]], [0.512, 1.0, 1.0, 0.997, 0.013, 0.006, 0.005]),
        "okay_so.wav": ([[2048, 13824]], [0.785, 0.999, 1.0, 1.0, 0.033, 0.006, 0.005]),
    }

    def test_the_pinned_file_gives_the_known_probabilities(self):
        vad = make_vad("silero")
        for name, (want_regions, want_probs) in self.EXPECTED.items():
            pcm = filler_16k(name)
            probs = vad.probabilities(pcm)
            self.assertEqual(regions(probs, 0.5, 0.35, len(pcm) // 2), want_regions, name)
            for got, want in zip(probs[4:44:6], want_probs):
                self.assertAlmostEqual(got, want, delta=0.002, msg=name)

    def test_pieces_of_any_size_give_what_the_whole_sound_gives(self):
        vad = make_vad("silero")
        pcm = filler_16k("hmm_let_me_think.wav")
        whole = vad.probabilities(pcm)
        vad.reset()
        got = []
        for i in range(0, len(pcm), 640):          # 20 ms, as the client sends it
            got += [level for _, level in vad.feed(pcm[i:i + 640])]
        self.assertEqual(len(got), len(pcm) // 1024)
        for a, b in zip(got, whole):
            self.assertAlmostEqual(a, b, delta=1e-6)

    def test_silence_and_a_hum_are_not_speech(self):
        vad = make_vad("silero")
        self.assertLess(max(vad.probabilities(b"\0" * 32000)), 0.1)
        hum = b"".join(struct.pack("<h", int(3000 * math.sin(2 * math.pi * 120 * i / 16000))) for i in range(16000))
        self.assertLess(max(vad.probabilities(hum)), 0.5)          # the loudness threshold calls this speech
        self.assertGreater(RmsVad().level(hum[:640]), 350)

    def test_a_file_that_is_not_the_pinned_one_is_refused(self):
        import duplex.vad as v
        saved = v.SILERO_SHA256
        v.SILERO_SHA256 = "0" * 64
        try:
            with self.assertRaises(RuntimeError):
                make_vad("silero")
        finally:
            v.SILERO_SHA256 = saved


def run_frames(ep, levels, frame=b"\1\0" * 512):
    """Feed one frame per level; returns [(time after the frame, action), ...]."""
    out = []
    for level in levels:
        for act in ep.frame(frame, level):
            out.append((round(ep.t_ms), act))
    return out


def events(acts):
    return [(t, a[1]["type"]) for t, a in acts if a[0] == "event"]


def silero_ep(**kw):
    d = dict(EarInput.DEFAULTS["silero"])
    d["min_silence_ms"] = 256      # the times in these tests are for this value, whatever the default is
    d.update(kw)
    return Endpointer(32, 0.5, 0.35, pre_roll_bytes=10240, chunk_bytes=10240, **d)


class EndpointerTest(unittest.TestCase):
    S, Q = 0.9, 0.02      # a frame of speech, a frame of silence

    def test_an_utterance_starts_stops_and_is_sealed(self):
        ep = silero_ep()
        acts = run_frames(ep, [self.Q] * 5 + [self.S] * 20 + [self.Q] * 40)
        self.assertEqual(events(acts), [(256, "speech_started"), (1056, "speech_stopped")])
        started = acts[0][1][1]
        self.assertEqual(started["audio_ms"], 160)                      # where the speech began, not where it was sure
        stopped = [a[1] for _, a in acts if a[0] == "event" and a[1]["type"] == "speech_stopped"][0]
        self.assertEqual(stopped["audio_ms"], 800)                      # where it ended, 256 ms before the event
        kinds = [(t, a[0]) for t, a in acts if a[0] != "event"]
        self.assertEqual(kinds, [(256, "open"), (576, "push"), (896, "push"), (1056, "flush"), (1600, "end")])
        flush = [a for _, a in acts if a[0] == "flush"][0]
        self.assertEqual((flush[3], flush[4]), (640, 1))                # speech_ms, first stop
        end = [a for _, a in acts if a[0] == "end"][0]
        self.assertEqual((end[2], end[5]), (b"", False))                # sealed 800 ms after the speech: no more sound

    def test_all_the_sound_reaches_the_stream_once(self):
        ep = silero_ep()
        frames = [bytes([i % 251, 0]) * 512 for i in range(90)]
        levels = [self.Q] * 12 + [self.S] * 20 + [self.Q] * 12 + [self.S] * 10 + [self.Q] * 36
        sent = b""
        for frame, level in zip(frames, levels):
            for act in ep.frame(frame, level):
                if act[0] in ("open", "push", "flush", "end"):
                    sent += act[2]
        # from the pre-roll (320 ms before speech was sure) to the second stop, the pause included, nothing twice
        first = 12 + 3 - 10
        last = 12 + 20 + 12 + 10 + 8
        self.assertEqual(sent, b"".join(frames[first:last]))

    def test_a_pause_shorter_than_the_silence_does_not_stop_it(self):
        ep = silero_ep()
        acts = run_frames(ep, [self.S] * 10 + [self.Q] * 7 + [self.S] * 10 + [self.Q] * 40)
        self.assertEqual([k for _, k in events(acts)], ["speech_started", "speech_stopped"])

    def test_a_level_between_off_and_on_neither_ends_speech_nor_begins_it(self):
        ep = silero_ep()
        acts = run_frames(ep, [0.4] * 10 + [self.S] * 5 + [0.4] * 20 + [self.Q] * 8)
        ev = events(acts)
        self.assertEqual(ev[0], (11 * 32 + 64, "speech_started"))
        self.assertEqual(ev[1], ((10 + 5 + 20 + 8) * 32, "speech_stopped"))

    def test_speech_that_goes_on_within_the_hold_is_the_same_item(self):
        ep = silero_ep()
        # 640 ms of speech, 544 ms of silence, speech again: "Wait, stop. ... Tell me about rivers instead."
        acts = run_frames(ep, [self.S] * 20 + [self.Q] * 17 + [self.S] * 30 + [self.Q] * 40)
        kinds = [k for _, k in events(acts)]
        self.assertEqual(kinds, ["speech_started", "speech_stopped", "speech_resumed", "speech_long", "speech_stopped"])
        items = {a[1]["item"] for _, a in acts if a[0] == "event"}
        self.assertEqual(items, {"ear_1"})
        resumed_at = [t for t, k in events(acts) if k == "speech_resumed"][0]
        long_at = [t for t, k in events(acts) if k == "speech_long"][0]
        self.assertEqual(resumed_at, (20 + 17 + 2) * 32)                 # two frames after the speech began again
        self.assertEqual(long_at, resumed_at)                           # 1.1 s after the start had passed in the pause
        self.assertEqual([a[4] for _, a in acts if a[0] == "flush"], [1, 2])
        self.assertEqual(len([a for _, a in acts if a[0] == "open"]), 1)

    def test_speech_after_the_hold_is_a_new_item(self):
        ep = silero_ep()
        acts = run_frames(ep, [self.S] * 10 + [self.Q] * 30 + [self.S] * 10 + [self.Q] * 40)
        self.assertEqual([k for _, k in events(acts)],
                         ["speech_started", "speech_stopped", "speech_started", "speech_stopped"])
        self.assertEqual([a[1] for _, a in acts if a[0] == "open"], ["ear_1", "ear_2"])
        # the first stream was ended before the second began
        order = [a[0] for _, a in acts if a[0] in ("open", "end")]
        self.assertEqual(order, ["open", "end", "open", "end"])

    def test_listening_sounds_never_reach_the_barge_in_time(self):
        for frames in (10, 20, 30):          # 320 to 960 ms: "yeah", "okay", "uh huh, yeah"
            ep = silero_ep()
            acts = run_frames(ep, [self.S] * frames + [self.Q] * 40)
            self.assertNotIn("speech_long", [k for _, k in events(acts)], frames)

    def test_speech_that_lasts_reaches_it_about_then(self):
        ep = silero_ep()
        acts = run_frames(ep, [self.Q] * 4 + [self.S] * 60)
        long_ev = [(t, a[1]) for t, a in acts if a[0] == "event" and a[1]["type"] == "speech_long"]
        self.assertEqual(len(long_ev), 1)
        t, ev = long_ev[0]
        self.assertEqual(t - 4 * 32, 1120)           # the first frame that ends 1.1 s or more after the speech began
        self.assertEqual(ev["speech_ms"], 1120)

    def test_the_loudness_detector_stops_as_it_did(self):
        d = EarInput.DEFAULTS["rms"]
        ep = Endpointer(20, 350, 350, pre_roll_bytes=10240, chunk_bytes=10240, **d)
        acts = run_frames(ep, [0] * 5 + [900] * 30 + [0] * 30, frame=b"\1\0" * 320)
        self.assertEqual(events(acts), [(200, "speech_started"), (960, "speech_stopped")])
        end = [a for _, a in acts if a[0] == "end"]
        self.assertEqual(len(end), 1)
        self.assertTrue(end[0][5])                   # the stop is final: the stream is ended at once and reported
        self.assertEqual([a[0] for _, a in acts if a[0] == "flush"], [])


def tone(ms, amplitude=4000):
    n = 16 * ms
    return b"".join(struct.pack("<h", int(amplitude * math.sin(2 * math.pi * 220 * i / 16000))) for i in range(n))


class FakeEar:
    """Stands in for llama-server's /v1/audio/streams."""

    def __init__(self):
        self.calls = []
        self.bytes = {}
        self.n = 0
        self.fail_open = False

    def app(self):
        app = web.Application()
        app.router.add_post("/v1/audio/streams", self.open)
        app.router.add_post("/v1/audio/streams/{sid}", self.push)
        app.router.add_post("/v1/audio/streams/{sid}/end", self.end)
        app.router.add_delete("/v1/audio/streams/{sid}", self.delete)
        return app

    async def open(self, request):
        if self.fail_open:
            return web.json_response({"error": "no"}, status=503)
        self.n += 1
        sid = f"aud_{self.n}"
        self.bytes[sid] = 0
        self.calls.append(("open", sid))
        return web.json_response({"id": sid})

    async def push(self, request):
        sid = request.match_info["sid"]
        self.bytes[sid] += len(await request.read())
        self.calls.append(("push", sid))
        return web.json_response({"id": sid})

    async def end(self, request):
        sid = request.match_info["sid"]
        self.bytes[sid] += len(await request.read())
        self.calls.append(("end", sid))
        return web.json_response({"id": sid})

    async def delete(self, request):
        self.calls.append(("delete", request.match_info["sid"]))
        return web.json_response({"deleted": True})


class EarInputTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.ear = FakeEar()
        self.runner = web.AppRunner(self.ear.app())
        await self.runner.setup()
        site = web.TCPSite(self.runner, "127.0.0.1", 0)
        await site.start()
        self.url = f"http://127.0.0.1:{site._server.sockets[0].getsockname()[1]}"
        self.events = []

    async def asyncTearDown(self):
        await self.runner.cleanup()

    async def feed(self, stage, pcm):
        for i in range(0, len(pcm), 640):
            await stage.feed(pcm[i:i + 640])

    async def settle(self, stage):
        while not stage._work_q.empty():
            await asyncio.sleep(0.01)
        await asyncio.sleep(0.05)

    async def test_the_loudness_detector_ends_the_stream_at_the_stop(self):
        stage = EarInput(self.events.append, llm_url=self.url, vad="rms")
        await stage.start()
        await self.feed(stage, b"\0" * 6400 + tone(600) + b"\0" * 16000)
        await self.settle(stage)
        self.assertEqual([e["type"] for e in self.events], ["speech_started", "speech_stopped", "final"])
        final = self.events[-1]
        self.assertEqual(final["audio_stream"], "aud_1")
        self.assertNotIn("open", final)
        # the lead-in, two pieces of 320 ms, and the rest with the end
        self.assertEqual([c[0] for c in self.ear.calls], ["open", "push", "push", "push", "end"])
        await stage.close()

    async def test_a_held_stream_is_pushed_reported_open_and_ended_later(self):
        # the loudness detector with a hold, so that the test needs no NumPy: the rule is the detector's own
        stage = EarInput(self.events.append, llm_url=self.url, vad="rms", hold_ms=800)
        await stage.start()
        await self.feed(stage, b"\0" * 6400 + tone(600) + b"\0" * 9600)          # 300 ms of silence: stopped, held
        await self.settle(stage)
        self.assertEqual([e["type"] for e in self.events], ["speech_started", "speech_stopped", "final"])
        self.assertTrue(self.events[-1]["open"])
        self.assertNotIn(("end", "aud_1"), self.ear.calls)
        await self.feed(stage, tone(400) + b"\0" * 9600)                         # the speaker goes on
        await self.settle(stage)
        # by then the caller has been at it for more than 1.1 s, which a session uses during a reply
        self.assertEqual([e["type"] for e in self.events][3:],
                         ["speech_resumed", "speech_long", "speech_stopped", "final"])
        self.assertEqual(self.events[-1]["stop"], 2)
        self.assertEqual(self.events[-1]["audio_stream"], "aud_1")
        self.assertEqual([c for c in self.ear.calls if c[0] == "open"], [("open", "aud_1")])
        await self.feed(stage, b"\0" * 32000)                                    # and then says no more
        await self.settle(stage)
        self.assertEqual(self.events[-1]["type"], "sealed")
        self.assertEqual(self.ear.calls[-1], ("end", "aud_1"))
        # all the sound up to the second stop in one stream, the pause included: the 200 ms before the speech
        # (the lead-in would take 320), 600 ms of speech, 300 of silence, 400 of speech, 260 of silence
        self.assertEqual(self.ear.bytes["aud_1"], (200 + 600 + 300 + 400 + 260) * 32)
        await stage.delete_stream("aud_1")
        await stage.close()
        self.assertEqual(self.ear.calls[-1], ("delete", "aud_1"))

    async def test_a_session_that_closes_mid_utterance_leaves_no_stream(self):
        stage = EarInput(self.events.append, llm_url=self.url, vad="rms", hold_ms=800)
        await stage.start()
        await self.feed(stage, b"\0" * 6400 + tone(600))
        await stage.close()
        self.assertEqual(self.ear.calls[-1], ("delete", "aud_1"))

    async def test_an_ear_that_does_not_answer_gives_an_empty_final(self):
        self.ear.fail_open = True
        stage = EarInput(self.events.append, llm_url=self.url, vad="rms", hold_ms=800)
        await stage.start()
        await self.feed(stage, b"\0" * 6400 + tone(600) + b"\0" * 32000)
        await self.settle(stage)
        finals = [e for e in self.events if e["type"] == "final"]
        self.assertEqual(len(finals), 1)
        self.assertNotIn("audio_stream", finals[0])
        self.assertEqual(self.events[-1]["type"], "sealed")
        await stage.close()

    @unittest.skipIf(np is None, "NumPy is not installed")
    async def test_silero_is_the_default_and_hears_a_real_voice(self):
        stage = EarInput(self.events.append, llm_url=self.url)
        self.assertEqual(stage.describe()["vad"], "silero")
        await stage.start()
        await self.feed(stage, filler_16k("okay_so.wav") + b"\0" * 32000)
        await self.settle(stage)
        self.assertEqual([e["type"] for e in self.events], ["speech_started", "speech_stopped", "final", "sealed"])
        self.assertEqual(self.events[0]["audio_ms"], 128)
        self.assertEqual(self.events[1]["audio_ms"], 864)
        await stage.close()


class FakeStage:
    name = "ear"
    rate = 16000
    fed_ms = 0.0

    def __init__(self):
        self.deleted = []

    async def start(self):
        pass

    async def feed(self, pcm):
        pass

    async def close(self):
        pass

    async def delete_stream(self, sid):
        self.deleted.append(sid)


class FakeLLM:
    """Answers after a moment, slowly enough to be interrupted. Keeps the messages of every request."""

    def __init__(self):
        self.requests = []

    async def stream(self, messages, on_first=None, on_reason=None, stats=None):
        self.requests.append([dict(m) for m in messages])
        await asyncio.sleep(0.03)
        if on_first:
            on_first()
        for piece in ("One sentence. ", "Two sentences. ", "Three sentences. ", "Four sentences."):
            yield piece
            await asyncio.sleep(0.2)


class FakeTTS:
    name = "fake"
    rate = 24000
    voice = "x"

    async def synth(self, text):
        return b"\0" * 48000 * 2          # two seconds of sound for each sentence

    def cancel(self):
        pass


def stream_of(msg):
    return msg["content"][0]["audio_stream"]["id"]


class SessionEarTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.sent = []
        self.audio = 0
        self.stage = FakeStage()
        self.llm = FakeLLM()

        async def send_json(obj):
            self.sent.append(obj)

        async def send_audio(pcm):
            self.audio += len(pcm)

        self.s = Session(send_json, send_audio, lambda cb: self.stage, FakeTTS(), self.llm)
        await self.s.start()

    async def asyncTearDown(self):
        await self.s.close()

    def types(self):
        return [m["type"] for m in self.sent]

    async def ev(self, **ev):
        self.s.on_input(ev)
        await asyncio.sleep(0.01)

    async def say(self, item, stream, stop=1, started=True, long=False):
        if started:
            await self.ev(type="speech_started", item=item, audio_ms=0)
        if long:
            await self.ev(type="speech_long", item=item, speech_ms=1120)
        await self.ev(type="speech_stopped", item=item, audio_ms=600)
        await self.ev(type="final", text="", item=item, audio_stream=stream, open=True, stop=stop, speech_ms=600)

    async def test_a_turn_is_answered_at_the_first_stop(self):
        await self.say("ear_1", "aud_1")
        await asyncio.sleep(0.1)
        self.assertEqual(len(self.llm.requests), 1)
        self.assertEqual(stream_of(self.llm.requests[0][-1]), "aud_1")
        await self.ev(type="sealed", item="ear_1", audio_stream="aud_1")
        self.assertNotIn("backchannel", self.types())
        self.assertEqual(self.stage.deleted, [])

    async def test_a_caller_who_goes_on_is_heard_as_one_turn(self):
        await self.say("ear_1", "aud_1")
        await asyncio.sleep(0.1)                                   # the reply has begun
        self.assertIn("audio_begin", self.types())
        await self.ev(type="speech_resumed", item="ear_1", stop=1, audio_ms=900)
        self.assertEqual(self.sent[-1], {"type": "audio_clear", "why": "continued"})
        self.assertNotIn("interrupted", self.types())
        self.assertEqual(self.s.history, [])                       # neither the half turn nor the half reply stays
        await self.say("ear_1", "aud_1", stop=2, started=False)
        await asyncio.sleep(1.0)
        self.assertEqual(len(self.llm.requests), 2)
        msgs = self.llm.requests[1]
        self.assertEqual([m["role"] for m in msgs], ["user"])      # one user message, the same stream, now whole
        self.assertEqual(stream_of(msgs[0]), "aud_1")
        self.assertEqual(self.s.active_streams, ["aud_1"])
        self.assertIn("reply_done", self.types())

    async def test_a_final_that_comes_after_the_caller_went_on_is_dropped(self):
        await self.ev(type="speech_started", item="ear_1", audio_ms=0)
        await self.ev(type="speech_stopped", item="ear_1", audio_ms=600)
        await self.ev(type="speech_resumed", item="ear_1", stop=1, audio_ms=900)
        await self.ev(type="final", text="", item="ear_1", audio_stream="aud_1", open=True, stop=1, speech_ms=600)
        await asyncio.sleep(0.1)
        self.assertEqual(self.llm.requests, [])
        await self.say("ear_1", "aud_1", stop=2, started=False)
        await asyncio.sleep(0.1)
        self.assertEqual(len(self.llm.requests), 1)

    async def test_a_listening_sound_during_a_reply_changes_nothing(self):
        await self.say("ear_1", "aud_1")
        await asyncio.sleep(0.1)
        await self.ev(type="sealed", item="ear_1", audio_stream="aud_1")
        await self.say("ear_2", "aud_2")                           # "yeah", while the reply plays
        self.assertNotIn("backchannel", self.types())              # not yet: the caller may go on
        await self.ev(type="sealed", item="ear_2", audio_stream="aud_2")
        self.assertIn("backchannel", self.types())
        self.assertNotIn("interrupted", self.types())
        self.assertNotIn("audio_clear", self.types())
        self.assertEqual(self.stage.deleted, ["aud_2"])
        await asyncio.sleep(1.0)
        self.assertIn("reply_done", self.types())
        self.assertEqual(len(self.llm.requests), 1)

    async def test_speech_during_a_reply_that_pauses_and_goes_on_interrupts(self):
        await self.say("ear_1", "aud_1")
        await asyncio.sleep(0.1)
        await self.ev(type="sealed", item="ear_1", audio_stream="aud_1")
        await self.say("ear_2", "aud_2")                           # "Wait, stop."
        await self.ev(type="speech_resumed", item="ear_2", stop=1, audio_ms=1440)
        self.assertNotIn("interrupted", self.types())
        await self.ev(type="speech_long", item="ear_2", speech_ms=1344)
        self.assertEqual([m for m in self.sent if m["type"] == "interrupted"][0]["by"], "duration")
        self.assertIn({"type": "audio_clear", "why": "barge_in"}, self.sent)
        self.assertNotIn("backchannel", self.types())
        await self.say("ear_2", "aud_2", stop=2, started=False)    # "... Tell me about rivers instead."
        await asyncio.sleep(0.1)
        self.assertEqual(len(self.llm.requests), 2)
        msgs = self.llm.requests[1]
        self.assertEqual([m["role"] for m in msgs], ["user", "assistant", "user"])
        self.assertTrue(msgs[1]["content"].endswith("[interrupted]"))
        self.assertEqual(stream_of(msgs[2]), "aud_2")              # the whole interruption is one sound
        self.assertEqual(self.stage.deleted, [])

    async def test_a_new_utterance_settles_a_listening_sound_that_was_not_sealed_yet(self):
        await self.say("ear_1", "aud_1")
        await asyncio.sleep(0.1)
        await self.say("ear_2", "aud_2")
        await self.ev(type="speech_started", item="ear_3", audio_ms=5000)
        self.assertIn("backchannel", self.types())
        self.assertEqual(self.stage.deleted, ["aud_2"])
        await self.ev(type="sealed", item="ear_2", audio_stream="aud_2")
        self.assertEqual(self.types().count("backchannel"), 1)

    async def test_a_stop_that_is_final_is_judged_at_once(self):
        # the loudness detector has no hold: its finals are not open
        await self.say("ear_1", "aud_1")
        await asyncio.sleep(0.1)
        await self.ev(type="speech_started", item="ear_2", audio_ms=0)
        await self.ev(type="speech_stopped", item="ear_2", audio_ms=400)
        await self.ev(type="final", text="", item="ear_2", audio_stream="aud_2", stop=1, speech_ms=400)
        self.assertIn("backchannel", self.types())
        self.assertEqual(self.stage.deleted, ["aud_2"])

    async def test_an_old_stream_goes_with_the_talk_before_it(self):
        self.s.history = [{"role": "user", "content": [{"type": "audio_stream", "audio_stream": {"id": f"aud_{i}"}}]}
                          if i % 2 == 0 else {"role": "assistant", "content": "ok"} for i in range(20)]
        self.s.active_streams = [f"aud_{i}" for i in range(0, 20, 2)]
        await self.say("ear_9", "aud_new")
        await asyncio.sleep(0.05)
        self.assertEqual(self.stage.deleted, ["aud_0"])
        named = [stream_of(m) for m in self.s.history if isinstance(m["content"], list)]
        self.assertNotIn("aud_0", named)
        self.assertEqual(named[-1], "aud_new")
        self.assertEqual(stream_of(self.llm.requests[0][-1]), "aud_new")
        self.assertNotIn("aud_0", [stream_of(m) for m in self.llm.requests[0] if isinstance(m["content"], list)])
        self.assertEqual(self.s.history[0]["role"], "user")
        self.assertEqual([m["role"] for m in self.llm.requests[0] if m["role"] != "system"][0], "user")


if __name__ == "__main__":
    unittest.main()
