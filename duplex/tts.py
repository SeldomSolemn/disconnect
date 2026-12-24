"""TTS stages: turn one sentence into sound.

A TTS stage has:
    rate                      sample rate of the PCM it returns
    await synth(text) -> bytes    16-bit little-endian mono PCM
    cancel()                  stop the synthesis in progress, if the stage can

Phonon runs through llama-tts built from the phone engine's llama.cpp commit 6a72ead81. The distribution's
llama-tts (b13190, 11 Dec 2026) is older than Phonon's tuned settings and stops after 7-8 frames.
"""

import asyncio
import io
import struct
import os
import tempfile
import wave

HOME = os.path.expanduser("~")
PINNED_TTS = f"{HOME}/.local/opt/llama-tts/bin/llama-tts"
PHONON_MODEL = "/mnt/ssd/llm/speech-models/phonon-check/phonon-31m-en-Q8_0.gguf"
# the voices file the phone uses, with default, Alfie, Easton, Harper, Tilly and Zoey (read only)
PHONON_VOICES = "/mnt/ssd/llm/phone/voice/mmproj-phonon-31m-en-voices-F32.gguf"


def wav_pcm(data):
    with wave.open(io.BytesIO(data)) as w:
        return w.readframes(w.getnframes()), w.getframerate()


class PhononTTS:
    name = "phonon"
    rate = 24000

    def __init__(self, voice="Harper", binary=PINNED_TTS, model=PHONON_MODEL, voices=PHONON_VOICES, threads=8, seed=None):
        self.voice = voice
        self.binary = binary
        self.model = model
        self.voices = voices
        self.threads = threads
        self.seed = seed
        self.proc = None
        self.lock = asyncio.Lock()

    def check(self):
        for p in (self.binary, self.model, self.voices):
            if not os.path.exists(p):
                raise RuntimeError(f"Phonon TTS: missing {p}")

    async def synth(self, text):
        text = text.strip()
        if not text:
            return b""
        async with self.lock:
            fd, path = tempfile.mkstemp(prefix="duplex-tts-", suffix=".wav")
            os.close(fd)
            try:
                cmd = [self.binary, "-m", self.model, "-mm", self.voices, "--tts-voice", self.voice,
                       "-p", text, "-o", path, "-t", str(self.threads)]
                if self.seed is not None:
                    cmd += ["-s", str(self.seed)]
                self.proc = await asyncio.create_subprocess_exec(
                    *cmd, stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.DEVNULL)
                rc = await self.proc.wait()
                if rc != 0:
                    if rc < 0:
                        return b""  # cancelled
                    raise RuntimeError(f"llama-tts exited with {rc}")
                with open(path, "rb") as f:
                    pcm, rate = wav_pcm(f.read())
                if rate != self.rate:
                    raise RuntimeError(f"Phonon returned {rate} Hz, expected {self.rate}")
                return pcm
            finally:
                self.proc = None
                try:
                    os.unlink(path)
                except FileNotFoundError:
                    pass

    def cancel(self):
        p = self.proc
        if p is not None and p.returncode is None:
            try:
                p.kill()
            except ProcessLookupError:
                pass


class SilentTTS:
    """A stand-in that makes silence of about the length of the text, for testing the loop without a voice."""

    name = "silent"
    rate = 24000

    def __init__(self, **_):
        pass

    def check(self):
        pass

    async def synth(self, text):
        seconds = max(0.3, len(text.split()) * 0.35)
        await asyncio.sleep(0.02)
        return b"\0\0" * int(seconds * self.rate)

    def cancel(self):
        pass


TTS = {"phonon": PhononTTS, "silent": SilentTTS}


def make_tts(name, **kw):
    if name not in TTS:
        raise ValueError(f"unknown TTS stage {name!r}; known: {', '.join(TTS)}")
    stage = TTS[name](**kw)
    stage.check()
    return stage


def phonon_voice_names(path=PHONON_VOICES):
    """The voice names in a Phonon voices file: the tensors named "voice.<name>". None if it cannot be read."""
    try:
        with open(path, "rb") as f:
            if f.read(4) != b"GGUF":
                return None
            _, n_tensors, n_kv = struct.unpack("<IQQ", f.read(20))

            def rstr():
                n = struct.unpack("<Q", f.read(8))[0]
                return f.read(n).decode("utf-8", "replace")

            sizes = {0: 1, 1: 1, 2: 2, 3: 2, 4: 4, 5: 4, 6: 4, 7: 1, 10: 8, 11: 8, 12: 8}

            def skip(t):
                if t in sizes:
                    f.seek(sizes[t], 1)
                elif t == 8:
                    rstr()
                elif t == 9:
                    et = struct.unpack("<I", f.read(4))[0]
                    n = struct.unpack("<Q", f.read(8))[0]
                    for _ in range(n):
                        skip(et)
                else:
                    raise ValueError(f"unknown GGUF value type {t}")

            for _ in range(n_kv):
                rstr()
                skip(struct.unpack("<I", f.read(4))[0])
            names = []
            for _ in range(n_tensors):
                name = rstr()
                n_dims = struct.unpack("<I", f.read(4))[0]
                f.seek(8 * n_dims + 4 + 8, 1)
                if name.startswith("voice."):
                    names.append(name[len("voice."):])
            return names
    except (OSError, ValueError, struct.error):
        return None


def pick_voice(wanted, default, path=PHONON_VOICES):
    """The voice a start message asks for, if the voices file has it; otherwise the server's own voice.

    A name the file does not have makes llama-tts exit with an error, which would leave the call without sound,
    so it is not passed on. An empty name, or something that is not a name, is the server's voice too.
    """
    if not isinstance(wanted, str) or not wanted.strip():
        return default
    wanted = wanted.strip()
    if wanted == default:
        return default
    names = phonon_voice_names(path)
    if names is not None and wanted in names:
        return wanted
    # a name the file does not have, or a file whose names cannot be read: the server's voice, which is known to work
    print(f"voice {wanted!r} is not used ({'voices: ' + ', '.join(names) if names is not None else 'the voices file cannot be read'});"
          f" using {default!r}", flush=True)
    return default
