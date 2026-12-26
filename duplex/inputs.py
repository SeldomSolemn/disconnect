"""Input stages: turn the caller's microphone audio into speech events.

An input stage is anything with this shape, so the Qwen4 streaming ear can replace the stand-in:

    stage = Stage(on_event)          # on_event(dict) is called on the event loop for every event
    await stage.start()
    await stage.feed(pcm_bytes)      # 16-bit little-endian mono PCM at stage.rate
    await stage.close()

Events (times are on the stage's own audio clock, in ms of audio fed so far):
    {"type": "speech_started", "audio_ms": int, "item": str}
    {"type": "speech_stopped", "audio_ms": int, "item": str}
    {"type": "speech_long", "speech_ms": int, "item": str}     # optional: the speech has gone on for the barge-in time
    {"type": "speech_interrupt", "item": str, "score": float}  # optional: the turn model hears the speech take the floor
    {"type": "speech_resumed", "audio_ms": int, "item": str, "stop": int}   # optional: the item's speech goes on
    {"type": "sealed", "item": str, "audio_stream": str}       # optional: the item can no longer go on
    {"type": "partial", "text": str, "item": str}              # text agreed so far, may be empty
    {"type": "final", "text": str, "item": str, "speech_ms": float}
      (or with "audio_stream": str when the ear streams audio directly to llama-server; with "open": true the
       item may still go on, and each later stop of it sends another final for the same stream; "stop" counts them)
"""

import asyncio
import glob
import json
import logging
import os

import aiohttp

log = logging.getLogger("duplex")

SPEECH_BIN = os.path.expanduser("~/src/speech.cpp/build/speech")
MODELS = "/mnt/ssd/llm/speech-models"


def _one(pattern):
    found = sorted(glob.glob(pattern))
    return found[0] if found else None


DEFAULT_ASR = _one(f"{MODELS}/sakasegawa--nemotron-3.5-asr-streaming-0.6b-GGUF/*/nemotron-3.5-asr-streaming-0.6B-Q8_0.gguf")
DEFAULT_VAD = _one(f"{MODELS}/sakasegawa--silero-vad-GGUF/*/silero-vad-309K-v6.2-F32.gguf")


class SpeechCppInput:
    """Stand-in input: speech.cpp streaming ASR (Nemotron 3.5 ASR streaming 0.6B) behind Silero VAD.

    speech.cpp reads raw PCM on stdin and writes OpenAI Realtime-style events, one JSON object per line.
    It reports no wall clock, so every event is stamped here with the time it was read.
    """

    name = "speechcpp"
    rate = 16000

    def __init__(self, on_event, asr=None, vad=None, threads=8, min_silence_ms=None, threshold=None, binary=SPEECH_BIN, **_):
        self.on_event = on_event
        self.asr = asr or DEFAULT_ASR
        self.vad = vad or DEFAULT_VAD
        self.threads = threads
        self.min_silence_ms = min_silence_ms
        self.threshold = threshold
        self.binary = binary
        self.proc = None
        self.reader = None
        self.fed_bytes = 0
        self._partial = {}

    async def start(self):
        if not self.asr or not self.vad:
            raise RuntimeError("speech.cpp ASR or VAD model not found")
        cmd = [self.binary, "asr", self.asr, "--vad", self.vad, "-", "--rate", str(self.rate),
               "--format", "json", "--device", "cpu", "--threads", str(self.threads)]
        if self.min_silence_ms is not None:
            cmd += ["--min-silence-duration-ms", str(self.min_silence_ms)]
        if self.threshold is not None:
            cmd += ["--threshold", str(self.threshold)]
        env = dict(os.environ, SPEECH_NO_UPDATE_CHECK="1")
        self.proc = await asyncio.create_subprocess_exec(
            *cmd, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.DEVNULL, env=env)
        self.reader = asyncio.create_task(self._read())

    @property
    def fed_ms(self):
        return self.fed_bytes / (self.rate * 2) * 1000.0

    async def feed(self, pcm):
        if self.proc is None or self.proc.stdin.is_closing():
            return
        self.fed_bytes += len(pcm)
        self.proc.stdin.write(pcm)
        try:
            await self.proc.stdin.drain()
        except (ConnectionResetError, BrokenPipeError):
            pass

    async def _read(self):
        loop = asyncio.get_running_loop()
        while True:
            line = await self.proc.stdout.readline()
            if not line:
                return
            at = loop.time()
            try:
                ev = json.loads(line)
            except ValueError:
                continue
            kind = ev.get("type", "")
            item = ev.get("item_id", "")
            if kind == "input_audio_buffer.speech_started":
                self.on_event({"type": "speech_started", "audio_ms": ev.get("audio_start_ms"), "item": item, "at": at})
            elif kind == "input_audio_buffer.speech_stopped":
                self.on_event({"type": "speech_stopped", "audio_ms": ev.get("audio_end_ms"), "item": item, "at": at})
            elif kind == "conversation.item.input_audio_transcription.delta":
                text = self._partial.get(item, "") + ev.get("delta", "")
                self._partial[item] = text
                self.on_event({"type": "partial", "text": text, "item": item, "at": at})
            elif kind == "conversation.item.input_audio_transcription.completed":
                self._partial.pop(item, None)
                self.on_event({"type": "final", "text": (ev.get("transcript") or "").strip(), "item": item,
                               "speech_ms": (ev.get("usage") or {}).get("seconds", 0) * 1000.0, "at": at})
            elif kind == "conversation.item.input_audio_transcription.failed":
                self._partial.pop(item, None)
                self.on_event({"type": "final", "text": "", "item": item, "speech_ms": 0, "at": at})

    async def close(self):
        if self.proc is None:
            return
        try:
            if not self.proc.stdin.is_closing():
                self.proc.stdin.close()
        except Exception:
            pass
        try:
            await asyncio.wait_for(self.proc.wait(), 2)
        except asyncio.TimeoutError:
            self.proc.kill()
            await self.proc.wait()
        if self.reader:
            self.reader.cancel()


class Endpointer:
    """Where an utterance begins, pauses, goes on and ends, from the frames of a voice detector. No I/O.

    frame() takes one frame and its level and returns what follows from it, in order:
        ("event", dict)                      an event for the session
        ("open", item, pcm)                  begin a stream with the sound just before the speech
        ("push", item, pcm)                  more sound of the utterance
        ("flush", item, pcm, speech_ms, n)   the speaker stopped (stop number n of the item): push the rest and report
                                             the stream, which stays open for hold_ms in case the speaker goes on
        ("end", item, pcm, speech_ms, n, announce)   end the stream; announce: report it, it was not reported open

    A stop comes after min_silence_ms without speech. With hold_ms above that, the item stays open: speech that
    begins again within hold_ms of the end of the speech before it goes into the same stream ("speech_resumed"),
    and only when hold_ms has passed is the item closed ("sealed" follows the end of its stream).
    """

    def __init__(self, frame_ms, on, off, min_speech_ms, min_silence_ms, hold_ms=0, resume_ms=None,
                 pre_roll_bytes=0, chunk_bytes=10240, barge_interrupt_ms=1100):
        self.frame_ms = frame_ms
        self.on = on
        self.off = off
        self.min_speech_ms = min_speech_ms
        self.min_silence_ms = min_silence_ms
        self.hold_ms = hold_ms if hold_ms > min_silence_ms else 0
        self.resume_ms = resume_ms if resume_ms is not None else min_speech_ms
        self.pre_roll_bytes = pre_roll_bytes
        self.chunk_bytes = chunk_bytes
        self.barge_interrupt_ms = barge_interrupt_ms
        self.t_ms = 0.0               # end of the last frame on the audio clock
        self.state = "idle"           # idle, speech, hold
        self.seq = 0
        self.item = None
        self.stops = 0                # stops of the current item so far
        self.start_ms = 0.0
        self.last_voiced_ms = 0.0
        self.silence_from = None      # in speech: where the silence that is being counted began
        self.voiced_ms = 0            # idle and hold: speech heard in a row
        self.long_sent = False
        self.pre_roll = bytearray()
        self.out = bytearray()

    def _chunks(self, acts):
        while len(self.out) >= self.chunk_bytes:
            acts.append(("push", self.item, bytes(self.out[:self.chunk_bytes])))
            del self.out[:self.chunk_bytes]

    def _may_stop(self, silence_ms):
        """Asked once the silence has lasted min_silence_ms: may the utterance stop now? (duplex/turn.py asks more.)"""
        return True

    def _barge_ms(self):
        return self.barge_interrupt_ms

    def _long(self, acts):
        speech_ms = self.t_ms - self.start_ms
        if not self.long_sent and speech_ms >= self._barge_ms():
            self.long_sent = True
            acts.append(("event", {"type": "speech_long", "item": self.item, "speech_ms": round(speech_ms)}))

    def frame(self, pcm, level):
        acts = []
        self.t_ms += self.frame_ms
        t = self.t_ms
        if self.state == "idle":
            self.pre_roll.extend(pcm)
            if len(self.pre_roll) > self.pre_roll_bytes:
                del self.pre_roll[:len(self.pre_roll) - self.pre_roll_bytes]
            # speech begins at a frame at or above `on` and is counted on while the frames stay at or above `off`
            if level < (self.off if self.voiced_ms else self.on):
                self.voiced_ms = 0
                return acts
            self.voiced_ms += self.frame_ms
            if self.voiced_ms < self.min_speech_ms:
                return acts
            self.state = "speech"
            self.seq += 1
            self.item = f"ear_{self.seq}"
            self.stops = 0
            self.start_ms = max(0.0, t - self.voiced_ms)
            self.last_voiced_ms = t
            self.silence_from = None
            self.long_sent = False
            acts.append(("event", {"type": "speech_started", "audio_ms": round(self.start_ms), "item": self.item}))
            acts.append(("open", self.item, bytes(self.pre_roll)))
            self.pre_roll.clear()
            self.out.clear()
            self.voiced_ms = 0
        elif self.state == "speech":
            self.out.extend(pcm)
            self._chunks(acts)
            if self.silence_from is None:
                if level < self.off:
                    self.silence_from = t - self.frame_ms
            elif level >= self.on:
                self.silence_from = None
            if self.silence_from is None:
                self.last_voiced_ms = t
                self._long(acts)
            elif t - self.silence_from >= self.min_silence_ms and self._may_stop(t - self.silence_from):
                speech_ms = round(max(0.0, self.last_voiced_ms - self.start_ms))
                tail = bytes(self.out)
                self.out.clear()
                self.stops += 1
                acts.append(("event", {"type": "speech_stopped", "audio_ms": round(self.last_voiced_ms),
                                       "item": self.item}))
                if self.hold_ms:
                    self.state = "hold"
                    self.voiced_ms = 0
                    acts.append(("flush", self.item, tail, speech_ms, self.stops))
                else:
                    self.state = "idle"
                    self.voiced_ms = 0
                    acts.append(("end", self.item, tail, speech_ms, self.stops, True))
                    self.item = None
        else:   # hold: the speaker stopped, the stream is still open
            self.out.extend(pcm)
            if level >= (self.off if self.voiced_ms else self.on):
                self.voiced_ms += self.frame_ms
                if self.voiced_ms >= self.resume_ms:
                    self.state = "speech"
                    self.silence_from = None
                    self.last_voiced_ms = t
                    acts.append(("event", {"type": "speech_resumed", "audio_ms": round(t - self.voiced_ms),
                                           "item": self.item, "stop": self.stops}))
                    self.voiced_ms = 0
                    self._chunks(acts)
                    self._long(acts)
            else:
                self.voiced_ms = 0
                if t - self.last_voiced_ms >= self.hold_ms:
                    # the silence since the stop is not part of the sound; its end is the lead-in of the next one
                    self.pre_roll = bytearray(self.out[-self.pre_roll_bytes:] if self.pre_roll_bytes else b"")
                    self.out.clear()
                    self.state = "idle"
                    acts.append(("end", self.item, b"", 0, self.stops, False))
                    self.item = None
        return acts


class EarInput:
    """Direct audio input to the Qwen4 streaming ear (/v1/audio/streams on llama-server).

    A voice detector (duplex/vad.py: Silero VAD on the CPU, or the older loudness threshold) finds the speech, and
    the sound goes to the ear in 320 ms pieces while the caller speaks. When the caller stops, a final event names
    the stream, so Qwen4 hears the sound itself, without a separate ASR pass. With Silero the stream stays open for
    a moment after the stop (see Endpointer): a caller who only paused is still heard as one utterance.
    """

    name = "ear"
    rate = 16000
    # per detector: speech this long begins an utterance, silence this long stops it, and the stream stays open
    # until this long after the speech ended
    DEFAULTS = {"silero": {"min_speech_ms": 96, "min_silence_ms": 160, "hold_ms": 800, "resume_ms": 64},
                "rms": {"min_speech_ms": 100, "min_silence_ms": 250, "hold_ms": 0, "resume_ms": 100}}

    def __init__(self, on_event, llm_url="http://127.0.0.1:8081", vad="silero", chunk_ms=320, pre_roll_ms=320,
                 min_silence_ms=None, min_speech_ms=None, hold_ms=None, threshold=None, rms_threshold=350,
                 barge_interrupt_ms=1100, vad_model=None, turn=None, turn_cfg=None, **_):
        from .vad import make_vad
        self.on_event = on_event
        self.llm_url = llm_url.rstrip("/")
        vad = vad or "silero"
        if vad == "rms":
            self.vad = make_vad("rms", threshold=rms_threshold if threshold is None else threshold)
        else:
            self.vad = make_vad(vad, threshold=0.5 if threshold is None else threshold, model=vad_model)
        d = self.DEFAULTS.get(vad, self.DEFAULTS["silero"])
        pick = lambda v, key: d[key] if v is None else v          # noqa: E731
        self.playing = lambda: False      # set by the session: is the reply being played
        make_ep, turn_kw = Endpointer, {}
        if turn is not None:
            # the turn model (duplex/turn.py): asked when the caller has finished and whether speech interrupts
            from .turn import TurnEndpointer
            make_ep = TurnEndpointer
            turn_kw = {"stream": turn.stream(), "cfg": turn_cfg, "playing": lambda: self.playing()}
        self.ep = make_ep(
            self.vad.frame_ms, self.vad.on, self.vad.off,
            min_speech_ms=pick(min_speech_ms, "min_speech_ms"), min_silence_ms=pick(min_silence_ms, "min_silence_ms"),
            hold_ms=pick(hold_ms, "hold_ms"), resume_ms=d["resume_ms"],
            pre_roll_bytes=((self.rate * 2 * pre_roll_ms) // 1000) & ~1,
            chunk_bytes=max(self.vad.frame_bytes, ((self.rate * 2 * chunk_ms) // 1000) & ~1),
            barge_interrupt_ms=barge_interrupt_ms, **turn_kw)
        self.fed_bytes = 0
        self._http = None
        self._work_q = asyncio.Queue()
        self._worker = None

    def describe(self):
        ep = self.ep
        return {"vad": self.vad.name, "frame_ms": self.vad.frame_ms, "threshold": self.vad.on,
                "min_speech_ms": ep.min_speech_ms, "min_silence_ms": ep.min_silence_ms, "hold_ms": ep.hold_ms,
                "barge_interrupt_ms": ep.barge_interrupt_ms,
                "turn": ep.cfg.describe() if hasattr(ep, "cfg") else None}

    async def start(self):
        self._http = aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=120))
        self._worker = asyncio.create_task(self._stream_worker())

    @property
    def fed_ms(self):
        return self.fed_bytes / (self.rate * 2) * 1000.0

    async def feed(self, pcm):
        if not pcm:
            return
        self.fed_bytes += len(pcm)
        loop = asyncio.get_running_loop()
        for frame, level in self.vad.feed(pcm):
            for act in self.ep.frame(frame, level):
                if act[0] == "event":
                    self.on_event(dict(act[1], at=loop.time()))
                else:
                    self._work_q.put_nowait(act)

    async def _post(self, path, data=None, what="push"):
        async with self._http.post(f"{self.llm_url}{path}", data=data) as r:
            if r.status != 200:
                raise RuntimeError(f"{what} -> HTTP {r.status}: {(await r.text())[:200]}")
            return await r.json()

    async def _stream_worker(self):
        """The requests to the ear, one at a time and in the order the sound came."""
        loop = asyncio.get_running_loop()
        streams = {}
        while True:
            job = await self._work_q.get()
            op = job[0]
            try:
                if op == "open":
                    _, item, pre_roll = job
                    sid = (await self._post("/v1/audio/streams", what="POST /v1/audio/streams"))["id"]
                    streams[item] = sid
                    n = len(pre_roll) & ~1
                    if n:
                        await self._post(f"/v1/audio/streams/{sid}", pre_roll[:n], "push pre-roll")
                elif op == "push":
                    _, item, chunk = job
                    sid = streams.get(item)
                    n = len(chunk) & ~1
                    if sid and n:
                        await self._post(f"/v1/audio/streams/{sid}", chunk[:n])
                elif op == "flush":
                    _, item, tail, speech_ms, stop = job
                    sid = streams.get(item)
                    if not sid:
                        self.on_event({"type": "final", "text": "", "item": item, "speech_ms": 0, "stop": stop,
                                       "at": loop.time()})
                        continue
                    t0 = loop.time()
                    n = len(tail) & ~1
                    if n:
                        await self._post(f"/v1/audio/streams/{sid}", tail[:n])
                    self.on_event({"type": "final", "text": "", "audio_stream": sid, "item": item, "open": True,
                                   "stop": stop, "speech_ms": speech_ms,
                                   "ear_end_ms": round((loop.time() - t0) * 1000), "at": loop.time()})
                elif op == "end":
                    _, item, tail, speech_ms, stop, announce = job
                    sid = streams.pop(item, None)
                    if not sid:
                        if announce:
                            self.on_event({"type": "final", "text": "", "item": item, "speech_ms": 0, "stop": stop,
                                           "at": loop.time()})
                        else:
                            self.on_event({"type": "sealed", "item": item, "at": loop.time()})
                        continue
                    t0 = loop.time()
                    try:
                        await self._post(f"/v1/audio/streams/{sid}/end", tail[:len(tail) & ~1], "end")
                    finally:
                        if not announce:
                            self.on_event({"type": "sealed", "item": item, "audio_stream": sid, "at": loop.time()})
                    if announce:
                        self.on_event({"type": "final", "text": "", "audio_stream": sid, "item": item, "stop": stop,
                                       "speech_ms": speech_ms, "ear_end_ms": round((loop.time() - t0) * 1000),
                                       "at": loop.time()})
                elif op == "delete":
                    async with self._http.delete(f"{self.llm_url}/v1/audio/streams/{job[1]}") as r:
                        await r.read()
                elif op == "close":
                    # streams of utterances that were still open when the session ended
                    for sid in streams.values():
                        async with self._http.delete(f"{self.llm_url}/v1/audio/streams/{sid}") as r:
                            await r.read()
                    return
            except asyncio.CancelledError:
                raise
            except Exception:
                log.exception("ear stream %s failed", op)
                if op == "flush" or (op == "end" and job[5]):
                    self.on_event({"type": "final", "text": "", "item": job[1], "speech_ms": 0, "stop": job[4],
                                   "at": loop.time()})

    async def delete_stream(self, stream_id):
        """Forget a stream. Goes through the same queue as the sound, so it comes after the end of that stream."""
        if self._worker is None or not stream_id:
            return
        self._work_q.put_nowait(("delete", stream_id))

    async def close(self):
        if self._worker:
            self._work_q.put_nowait(("close",))
            try:
                await asyncio.wait_for(self._worker, 3)
            except (asyncio.TimeoutError, asyncio.CancelledError, Exception):
                self._worker.cancel()
                try:
                    await self._worker
                except (asyncio.CancelledError, Exception):
                    pass
            self._worker = None
        if self._http:
            await self._http.close()
            self._http = None


INPUTS = {"speechcpp": SpeechCppInput, "ear": EarInput}


def make_input(name, on_event, **kw):
    if name not in INPUTS:
        raise ValueError(f"unknown input stage {name!r}; known: {', '.join(INPUTS)}")
    return INPUTS[name](on_event, **kw)
