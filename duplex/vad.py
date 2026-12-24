"""Voice detectors for the ear input: is someone speaking in this piece of sound?

A detector has:
    frame_ms              length of the frames it judges
    on, off               a frame at or above `on` is speech; once speech has begun, silence is a frame below `off`
    feed(pcm) -> [(frame_bytes, level), ...]     16-bit little-endian mono PCM at 16 kHz, any amount at a time

SileroVad is Silero VAD v6.2 (MIT, github.com/snakers4/silero-vad), computed here with NumPy from the weights in
duplex/models/. The file is the one speech.cpp reads, its SHA-256 is checked before use, nothing is downloaded and
nothing leaves the process. One 32 ms frame takes well under a millisecond on one CPU core.

RmsVad is the detector the ear input started with: the loudness of 20 ms frames against a fixed threshold. It hears
a hum or a knock as speech and a quiet word ending as silence. Kept for comparison (--ear-vad rms).
"""

import array
import hashlib
import math
import os
import struct

HERE = os.path.dirname(os.path.abspath(__file__))
SILERO_MODEL = os.path.join(HERE, "models", "silero-vad-309K-v6.2-F32.gguf")
SILERO_SHA256 = "2fc312514e5fc4fa4ffd02b25c76a4853fa4130e8fb9777d01502183b01238cb"
RATE = 16000


class RmsVad:
    name = "rms"
    frame_ms = 20

    def __init__(self, threshold=350, **_):
        self.on = self.off = float(threshold)
        self.frame_bytes = RATE * 2 * self.frame_ms // 1000
        self._buf = bytearray()

    @staticmethod
    def level(frame):
        samples = array.array("h")
        samples.frombytes(frame)
        if not samples:
            return 0.0
        return math.sqrt(sum(s * s for s in samples) / len(samples))

    def feed(self, pcm):
        self._buf.extend(pcm)
        out = []
        while len(self._buf) >= self.frame_bytes:
            frame = bytes(self._buf[:self.frame_bytes])
            del self._buf[:self.frame_bytes]
            out.append((frame, self.level(frame)))
        return out

    def reset(self):
        self._buf.clear()


def read_gguf(path):
    """The metadata and the float32 tensors of a small GGUF file (versions 2 and 3, little-endian)."""
    import numpy as np
    with open(path, "rb") as f:
        data = f.read()
    if data[:4] != b"GGUF":
        raise ValueError(f"{path}: not a GGUF file")
    pos = 4

    def take(fmt):
        nonlocal pos
        v = struct.unpack_from(fmt, data, pos)
        pos += struct.calcsize(fmt)
        return v if len(v) > 1 else v[0]

    def text():
        nonlocal pos
        n = take("<Q")
        s = data[pos:pos + n].decode("utf-8")
        pos += n
        return s

    scalar = {0: "<B", 1: "<b", 2: "<H", 3: "<h", 4: "<I", 5: "<i", 6: "<f", 7: "<?", 10: "<Q", 11: "<q", 12: "<d"}

    def value(kind):
        if kind == 8:
            return text()
        if kind == 9:
            inner, n = take("<IQ")
            return [value(inner) for _ in range(n)]
        return take(scalar[kind])

    version, n_tensors, n_kv = take("<IQQ")
    if version not in (2, 3):
        raise ValueError(f"{path}: GGUF version {version} is not supported")
    meta = {}
    for _ in range(n_kv):
        key = text()
        meta[key] = value(take("<I"))
    infos = []
    for _ in range(n_tensors):
        name = text()
        dims = [take("<Q") for _ in range(take("<I"))]
        kind, offset = take("<IQ")
        if kind != 0:
            raise ValueError(f"{path}: tensor {name} is not float32")
        infos.append((name, dims, offset))
    align = meta.get("general.alignment", 32)
    base = (pos + align - 1) // align * align
    tensors = {}
    for name, dims, offset in infos:
        count = 1
        for d in dims:
            count *= d
        # ggml lists the last NumPy axis first
        tensors[name] = np.frombuffer(data, "<f4", count, base + offset).reshape(dims[::-1]).astype(np.float32)
    return meta, tensors


class SileroVad:
    """Silero VAD v6.2, 16 kHz: the speech probability of each 32 ms frame, given the frames before it.

    A frame goes in with the 4 ms before it, reflected at its end. Then: the magnitudes of a short-time Fourier
    transform (4 columns), four convolutions with a ReLU each (they leave one column), one LSTM cell whose state
    carries from frame to frame, and a ReLU, a weighted sum and a sigmoid.
    """

    name = "silero"

    def __init__(self, threshold=0.5, model=None, check_sha256=True, **_):
        import numpy as np
        self.np = np
        path = model or SILERO_MODEL
        if not os.path.exists(path):
            raise RuntimeError(f"Silero VAD: the model file is missing: {path}")
        if check_sha256 and path == SILERO_MODEL:
            with open(path, "rb") as f:
                digest = hashlib.sha256(f.read()).hexdigest()
            if digest != SILERO_SHA256:
                raise RuntimeError(f"Silero VAD: {path} is not the pinned file (SHA-256 {digest})")
        meta, t = read_gguf(path)
        if meta.get("general.architecture") != "silero-vad" or meta.get("speech.sample_rate") != RATE:
            raise RuntimeError(f"Silero VAD: {path} is not a 16 kHz Silero VAD file")
        self.chunk = meta["silero-vad.chunk_size"]
        self.context = meta["silero-vad.context_size"]
        self.n_fft = meta["silero-vad.stft.n_fft"]
        self.hop = meta["silero-vad.stft.hop_length"]
        self.reflect = meta["silero-vad.stft.reflect"]
        self.bins = self.n_fft // 2 + 1
        self.basis_t = np.ascontiguousarray(t["stft.basis"].T)            # [n_fft, 2 * bins]: real parts, then imaginary
        self.blocks = []
        for i, (stride, pad) in enumerate(zip(meta["silero-vad.encoder.strides"], meta["silero-vad.encoder.padding"])):
            w = t[f"encoder.{i}.weight"]                                  # [out, in, width]
            self.blocks.append((np.ascontiguousarray(w.reshape(w.shape[0], -1).T), t[f"encoder.{i}.bias"],
                                w.shape[2], stride, pad))
        self.w_ih = t["lstm.ih.weight"]
        self.w_hh = t["lstm.hh.weight"]
        self.bias = t["lstm.bias"]
        self.w_out = t["decoder.weight"].reshape(-1)
        self.b_out = float(t["decoder.bias"].reshape(-1)[0])
        self.hidden = self.w_hh.shape[1]
        self.frame_ms = self.chunk * 1000 // RATE
        self.frame_bytes = self.chunk * 2
        self.on = float(threshold)
        # where a region ends, as Silero's get_speech_timestamps() has it: 0.15 under the threshold, 0.01 at least
        self.off = max(self.on - float(meta.get("silero-vad.neg_threshold_offset", 0.15)),
                       float(meta.get("silero-vad.neg_threshold_floor", 0.01)))
        self._buf = bytearray()
        self.reset()

    def reset(self):
        np = self.np
        self._buf.clear()
        self._h = np.zeros(self.hidden, np.float32)
        self._c = np.zeros(self.hidden, np.float32)
        self._ctx = np.zeros(self.context, np.float32)

    def probability(self, samples):
        """The speech probability of one frame: `chunk` float32 samples between -1 and 1."""
        np = self.np
        x = np.concatenate([self._ctx, samples])
        self._ctx = samples[-self.context:].copy()
        x = np.concatenate([x, x[-2:-2 - self.reflect:-1]])
        n = (len(x) - self.n_fft) // self.hop + 1
        frames = np.stack([x[i * self.hop:i * self.hop + self.n_fft] for i in range(n)])
        s = frames @ self.basis_t
        y = np.sqrt(s[:, :self.bins] ** 2 + s[:, self.bins:] ** 2).T          # [bins, columns]
        for w_t, b, width, stride, pad in self.blocks:
            y = np.pad(y, ((0, 0), (pad, pad)))
            m = (y.shape[1] - width) // stride + 1
            cols = np.stack([y[:, i * stride:i * stride + width].reshape(-1) for i in range(m)])
            y = np.maximum(cols @ w_t + b, 0).T                               # [out, columns]
        if y.shape[1] != 1:
            raise RuntimeError("Silero VAD: the encoder left more than one column")
        g = self.w_ih @ y[:, 0] + self.w_hh @ self._h + self.bias
        h = self.hidden
        sig = lambda v: 1.0 / (1.0 + np.exp(-v))                              # noqa: E731
        self._c = (sig(g[h:2 * h]) * self._c + sig(g[:h]) * np.tanh(g[2 * h:3 * h])).astype(np.float32)
        self._h = (sig(g[3 * h:]) * np.tanh(self._c)).astype(np.float32)
        return float(sig(self.w_out @ np.maximum(self._h, 0) + self.b_out))

    def feed(self, pcm):
        np = self.np
        self._buf.extend(pcm)
        out = []
        while len(self._buf) >= self.frame_bytes:
            frame = bytes(self._buf[:self.frame_bytes])
            del self._buf[:self.frame_bytes]
            samples = np.frombuffer(frame, "<i2").astype(np.float32) / 32768.0
            out.append((frame, self.probability(samples)))
        return out

    def probabilities(self, pcm):
        """The probabilities of a whole sound from a fresh state, its last frame filled up with silence."""
        self.reset()
        pcm = bytes(pcm) + b"\0" * (-len(pcm) % self.frame_bytes)
        out = [level for _, level in self.feed(pcm)]
        self.reset()
        return out


VADS = {"silero": SileroVad, "rms": RmsVad}


def make_vad(name, **kw):
    if name not in VADS:
        raise ValueError(f"unknown voice detector {name!r}; known: {', '.join(VADS)}")
    return VADS[name](**kw)
