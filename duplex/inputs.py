"""Input stages: turn the caller's microphone audio into speech events.

An input stage is anything with this shape, so the Qwen4 streaming ear can replace the stand-in later:

    stage = Stage(on_event)          # on_event(dict) is called on the event loop for every event
    await stage.start()
    await stage.feed(pcm_bytes)      # 16-bit little-endian mono PCM at stage.rate
    await stage.close()

Events (times are on the stage's own audio clock, in ms of audio fed so far):
    {"type": "speech_started", "audio_ms": int, "item": str}
    {"type": "speech_stopped", "audio_ms": int, "item": str}
    {"type": "partial", "text": str, "item": str}          # text agreed so far, may be empty
    {"type": "final", "text": str, "item": str, "speech_ms": float}
"""

import asyncio
import glob
import json
import os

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

    def __init__(self, on_event, asr=None, vad=None, threads=8, min_silence_ms=None, threshold=None, binary=SPEECH_BIN):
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


INPUTS = {"speechcpp": SpeechCppInput}


def make_input(name, on_event, **kw):
    if name not in INPUTS:
        raise ValueError(f"unknown input stage {name!r}; known: {', '.join(INPUTS)}")
    return INPUTS[name](on_event, **kw)
