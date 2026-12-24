"""Input stages: turn the caller's microphone audio into speech events.

An input stage is anything with this shape, so the Qwen4 streaming ear can replace the stand-in:

    stage = Stage(on_event)          # on_event(dict) is called on the event loop for every event
    await stage.start()
    await stage.feed(pcm_bytes)      # 16-bit little-endian mono PCM at stage.rate
    await stage.close()

Events (times are on the stage's own audio clock, in ms of audio fed so far):
    {"type": "speech_started", "audio_ms": int, "item": str}
    {"type": "speech_stopped", "audio_ms": int, "item": str}
    {"type": "speech_long", "speech_ms": int, "item": str}     # optional: speech exceeded barge-in duration
    {"type": "partial", "text": str, "item": str}              # text agreed so far, may be empty
    {"type": "final", "text": str, "item": str, "speech_ms": float}
      (or with "audio_stream": str when the ear streams audio directly to llama-server)
"""

import array
import asyncio
import glob
import json
import logging
import math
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


class EarInput:
    """Direct audio input to the Qwen4 streaming ear (/v1/audio/streams on llama-server).

    Uses a lightweight 20 ms RMS VAD to detect speech boundaries and streams 320 ms PCM16 chunks
    directly to the ear while the user is speaking. When speech stops, ends the stream and emits a
    final event carrying the audio_stream id so Qwen4 hears the audio without a separate ASR pass.
    """

    name = "ear"
    rate = 16000

    def __init__(self, on_event, llm_url="http://127.0.0.1:8081", chunk_ms=320, pre_roll_ms=320,
                 min_silence_ms=250, min_speech_ms=100, rms_threshold=350, barge_interrupt_ms=1100, **_):
        self.on_event = on_event
        self.llm_url = llm_url.rstrip("/")
        self.frame_ms = 20
        self.frame_bytes = (self.rate * 2 * self.frame_ms) // 1000
        self.chunk_bytes = max(self.frame_bytes, ((self.rate * 2 * chunk_ms) // 1000) & ~1)
        self.pre_roll_bytes = ((self.rate * 2 * pre_roll_ms) // 1000) & ~1
        self.min_silence_ms = min_silence_ms
        self.min_speech_ms = min_speech_ms
        self.rms_threshold = rms_threshold
        self.barge_interrupt_ms = barge_interrupt_ms
        self.fed_bytes = 0
        self._processed_bytes = 0
        self._pcm_buf = bytearray()
        self._pre_roll = bytearray()
        self._out_buf = bytearray()
        self._in_speech = False
        self._voiced_ms = 0
        self._silence_ms = 0
        self._start_ms = 0.0
        self._last_voiced_ms = 0.0
        self._long_sent = False
        self._seq = 0
        self._item = None
        self._http = None
        self._work_q = asyncio.Queue()
        self._worker = None

    async def start(self):
        self._http = aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=120))
        self._worker = asyncio.create_task(self._stream_worker())

    @property
    def fed_ms(self):
        return self.fed_bytes / (self.rate * 2) * 1000.0

    @staticmethod
    def _frame_rms(frame):
        samples = array.array("h")
        samples.frombytes(frame)
        if not samples:
            return 0.0
        return math.sqrt(sum(s * s for s in samples) / len(samples))

    async def feed(self, pcm):
        if not pcm:
            return
        self.fed_bytes += len(pcm)
        self._pcm_buf.extend(pcm)
        loop = asyncio.get_running_loop()
        while len(self._pcm_buf) >= self.frame_bytes:
            frame = bytes(self._pcm_buf[:self.frame_bytes])
            del self._pcm_buf[:self.frame_bytes]
            self._processed_bytes += self.frame_bytes
            frame_end_ms = self._processed_bytes / (self.rate * 2) * 1000.0
            rms = self._frame_rms(frame)

            if not self._in_speech:
                self._pre_roll.extend(frame)
                if len(self._pre_roll) > self.pre_roll_bytes:
                    del self._pre_roll[:len(self._pre_roll) - self.pre_roll_bytes]
                if rms >= self.rms_threshold:
                    self._voiced_ms += self.frame_ms
                    if self._voiced_ms >= self.min_speech_ms:
                        self._in_speech = True
                        self._seq += 1
                        self._item = f"ear_{self._seq}"
                        self._start_ms = max(0.0, frame_end_ms - self._voiced_ms)
                        self._last_voiced_ms = frame_end_ms
                        self._silence_ms = 0
                        self._long_sent = False
                        self.on_event({"type": "speech_started", "audio_ms": round(self._start_ms),
                                       "item": self._item, "at": loop.time()})
                        self._work_q.put_nowait(("open", self._item, bytes(self._pre_roll)))
                        self._pre_roll.clear()
                        self._out_buf.clear()
                else:
                    self._voiced_ms = 0
            else:
                self._out_buf.extend(frame)
                if len(self._out_buf) >= self.chunk_bytes:
                    n = len(self._out_buf) & ~1
                    chunk = bytes(self._out_buf[:n])
                    del self._out_buf[:n]
                    self._work_q.put_nowait(("push", self._item, chunk))
                if rms >= self.rms_threshold:
                    self._last_voiced_ms = frame_end_ms
                    self._silence_ms = 0
                    speech_ms = frame_end_ms - self._start_ms
                    if not self._long_sent and speech_ms >= self.barge_interrupt_ms:
                        self._long_sent = True
                        self.on_event({"type": "speech_long", "item": self._item,
                                       "speech_ms": round(speech_ms), "at": loop.time()})
                else:
                    self._silence_ms += self.frame_ms
                    if self._silence_ms >= self.min_silence_ms:
                        self._in_speech = False
                        self._voiced_ms = 0
                        speech_ms = max(0.0, self._last_voiced_ms - self._start_ms)
                        n = len(self._out_buf) & ~1
                        tail = bytes(self._out_buf[:n])
                        self._out_buf.clear()
                        item = self._item
                        self._item = None
                        self.on_event({"type": "speech_stopped", "audio_ms": round(self._last_voiced_ms),
                                       "item": item, "at": loop.time()})
                        self._work_q.put_nowait(("end", item, tail, round(speech_ms)))

    async def _stream_worker(self):
        loop = asyncio.get_running_loop()
        streams = {}
        while True:
            job = await self._work_q.get()
            op = job[0]
            try:
                if op == "open":
                    _, item, pre_roll = job
                    async with self._http.post(f"{self.llm_url}/v1/audio/streams") as r:
                        if r.status != 200:
                            raise RuntimeError(f"POST /v1/audio/streams -> HTTP {r.status}: {(await r.text())[:200]}")
                        sid = (await r.json())["id"]
                    streams[item] = sid
                    if pre_roll:
                        n = len(pre_roll) & ~1
                        if n:
                            async with self._http.post(f"{self.llm_url}/v1/audio/streams/{sid}", data=pre_roll[:n]) as r:
                                if r.status != 200:
                                    raise RuntimeError(f"push pre-roll -> HTTP {r.status}: {(await r.text())[:200]}")
                elif op == "push":
                    _, item, chunk = job
                    sid = streams.get(item)
                    if sid and chunk:
                        async with self._http.post(f"{self.llm_url}/v1/audio/streams/{sid}", data=chunk) as r:
                            if r.status != 200:
                                raise RuntimeError(f"push -> HTTP {r.status}: {(await r.text())[:200]}")
                elif op == "end":
                    _, item, tail, speech_ms = job
                    sid = streams.pop(item, None)
                    if not sid:
                        self.on_event({"type": "final", "text": "", "item": item, "speech_ms": 0, "at": loop.time()})
                        continue
                    t0 = loop.time()
                    async with self._http.post(f"{self.llm_url}/v1/audio/streams/{sid}/end", data=tail) as r:
                        if r.status != 200:
                            raise RuntimeError(f"end -> HTTP {r.status}: {(await r.text())[:200]}")
                        await r.json()
                    ear_end_ms = round((loop.time() - t0) * 1000)
                    self.on_event({"type": "final", "text": "", "audio_stream": sid, "item": item,
                                   "speech_ms": speech_ms, "ear_end_ms": ear_end_ms, "at": loop.time()})
            except asyncio.CancelledError:
                raise
            except Exception as exc:
                log.exception("ear stream %s failed", op)
                if op == "end":
                    self.on_event({"type": "final", "text": "", "item": job[1], "speech_ms": 0, "at": loop.time()})

    async def delete_stream(self, stream_id):
        if not self._http or self._http.closed or not stream_id:
            return
        try:
            async with self._http.delete(f"{self.llm_url}/v1/audio/streams/{stream_id}") as r:
                await r.read()
        except Exception:
            pass

    async def close(self):
        if self._worker:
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
