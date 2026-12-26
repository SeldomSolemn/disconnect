"""turn-1-mini v2 on the CPU: has the caller finished, and is this new sound an interruption or a listening sound?

The model is turn-1-mini by p99lab (Apache-2.0, https://huggingface.co/p99lab/turn-1-mini): 5.4M parameters, audio
only, causal. It is computed here with NumPy from the model's own weights file, `turn-1-mini-v2.safetensors`, whose
SHA-256 is checked before use. The file is not part of the repository (21 MB): `python3 -m duplex turn fetch` gets it
once, and the server never downloads anything. Without the file the ear input works as it did before.

For every 20 ms of sound the model gives, for the one channel it hears (the caller):

    vad        P(the caller is speaking)
    eot        P(the caller's turn is over), from the caller's sound alone (the model's v1 score)
    eot_rest   the same, corrected with what the other side is doing (here: is the reply being played)
    int        P(this new sound takes the floor), as opposed to a listening sound ("mm-hm", "yeah") or a laugh
    int_rest   the same, given what the other side is doing

It works in steps of 160 ms (8 values each). `TurnStream.now()` gives the values for the sound heard so far without
waiting for the step to fill up.

What is computed, as in the model's own code (p99turn 2.0.0, mini.py and mini2.py):
    the sound limited to 4 kHz (16 kHz to 8 kHz and back, with the sound after "now" counted as zero);
    80 log-mel bands, 25 ms window, 10 ms hop;
    two causal convolutions (the second halves the rate: 20 ms frames);
    six transformer layers of width 256 that see 1.2 s back (cached keys and values, relative positions);
    the heads: v1's first layer, the activity module, the correction from the other side, the INT head.
"""

import hashlib
import json
import math
import os
import struct

HERE = os.path.dirname(os.path.abspath(__file__))
TURN_FILE = "turn-1-mini-v2.safetensors"
TURN_MODEL = os.path.join(HERE, "models", TURN_FILE)
TURN_SHA256 = "020f1d22f5199a007064c269acfbbe6e4707399735b02216915b496a67c6cc03"
TURN_REVISION = "d548240397d5449901559eb09f87cdfcad70420e"
TURN_URL = f"https://huggingface.co/p99lab/turn-1-mini/resolve/{TURN_REVISION}/{TURN_FILE}"
TURN_BYTES = 21485844

RATE = 16000
N_FFT, HOP, N_MELS = 400, 160, 80
STEP = 16 * HOP                       # one step: 160 ms, 16 log-mel frames, 8 values
FRAME = 2 * HOP                       # the sound of one value: 20 ms
FRAMES = STEP // FRAME
HIST = N_FFT - HOP + 64               # sound kept from before a step: the log-mel's left side and the filter's reach
LAGS = (0, 1, 2, 3, 5, 8, 12, 18, 25, 35, 50)     # how far back (in 20 ms frames) the other side's activity is read
OUTPUTS = ("vad", "eot", "eot_rest", "int", "int_rest")


def sha256_of(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def read_safetensors(path):
    """The float32 tensors of a safetensors file: 8 bytes of header length, a JSON header, then the numbers."""
    import numpy as np
    with open(path, "rb") as f:
        data = f.read()
    (n,) = struct.unpack_from("<Q", data, 0)
    if n > len(data) - 8:
        raise ValueError(f"{path}: not a safetensors file")
    header = json.loads(data[8:8 + n])
    out = {}
    for name, info in header.items():
        if name == "__metadata__":
            continue
        if info["dtype"] != "F32":
            raise ValueError(f"{path}: tensor {name} is {info['dtype']}, not float32")
        a, b = info["data_offsets"]
        out[name] = np.frombuffer(data, "<f4", (b - a) // 4, 8 + n + a).reshape(info["shape"]).astype(np.float32)
    return out


def _erf(x):
    """The error function to 1.5e-7 (Abramowitz and Stegun 7.1.26); NumPy has none."""
    import numpy as np
    a = np.abs(x)
    t = 1.0 / (1.0 + 0.3275911 * a)
    y = 1.0 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t \
        * np.exp(-a * a)
    return np.sign(x) * y


def _gelu(x):
    return 0.5 * x * (1.0 + _erf(x * 0.7071067811865476))


def _sigmoid(x):
    import numpy as np
    return 1.0 / (1.0 + np.exp(-x))


def _pick_product(np):
    """The faster of NumPy's two ways to multiply a few rows by a weight matrix on this machine. With a tuned BLAS
    that is the @ operator; with the plain reference BLAS, einsum's own loops are about three times faster."""
    import time
    rng = np.random.default_rng(0)
    x, w = rng.standard_normal((FRAMES, 256), np.float32), rng.standard_normal((256, 1024), np.float32)
    ways = {"matmul": np.matmul, "einsum": lambda a, b: np.einsum("ij,jk->ik", a, b)}
    best = {}
    for name, fn in ways.items():
        fn(x, w)
        times = []
        for _ in range(5):
            t = time.perf_counter()
            fn(x, w)
            times.append(time.perf_counter() - t)
        best[name] = min(times)
    name = min(best, key=best.get)
    return name, ways[name]


def _half_band():
    """The filter SciPy's resample_poly() uses for a factor of 2: 41 taps, a Kaiser window (beta 5), unit gain."""
    import numpy as np
    m = np.arange(41) - 20
    h = 0.5 * np.sinc(0.5 * m) * np.kaiser(41, 5.0)
    return h / h.sum()


def _mel_bank():
    """80 triangles on the bins of a 400-point transform, 20 Hz to 8 kHz, as the model's code builds them (it places
    the corners with float32 arithmetic, so that is done here too)."""
    import numpy as np
    f32 = np.float32
    lo, hi = 2595 * math.log10(1 + 20.0 / 700), 2595 * math.log10(1 + (RATE / 2) / 700)
    n = N_MELS + 2
    # torch.linspace in float32: from the start up to the middle, from the end back after it
    step = (f32(hi) - f32(lo)) / f32(n - 1)
    mels = [f32(lo) + step * f32(i) if i < n // 2 else f32(hi) - step * f32(n - 1 - i) for i in range(n)]
    hz = np.array([700 * (10 ** (float(m) / 2595) - 1) for m in mels], np.float32)
    bins = np.floor(f32(N_FFT + 1) * hz / f32(RATE)).astype(int)
    fb = np.zeros((N_MELS, N_FFT // 2 + 1), np.float32)
    for i in range(N_MELS):
        left, mid, right = bins[i], bins[i + 1], bins[i + 2]
        for k in range(left, mid):
            fb[i, k] = (k - left) / max(1, mid - left)
        for k in range(mid, right):
            fb[i, k] = (right - k) / max(1, right - mid)
    return fb


class TurnModel:
    """The weights, shared by every call. A call has its own TurnStream (`stream()`)."""

    name = "turn-1-mini-v2"

    def __init__(self, path=None, check_sha256=True):
        import numpy as np
        self.np = np
        self.product, self.mm = _pick_product(np)
        self.path = path or TURN_MODEL
        if not os.path.exists(self.path):
            raise RuntimeError(f"turn model: the weights file is missing: {self.path} "
                               f"(python3 -m duplex turn fetch gets it)")
        if check_sha256:
            digest = sha256_of(self.path)
            if digest != TURN_SHA256:
                raise RuntimeError(f"turn model: {self.path} is not the pinned file (SHA-256 {digest})")
        t = read_safetensors(self.path)
        self.parameters = sum(v.size for k, v in t.items() if not k.endswith((".cal", ".readout")))
        c = np.ascontiguousarray
        self.window = (0.5 - 0.5 * np.cos(2 * np.pi * np.arange(N_FFT) / N_FFT)).astype(np.float32)
        self.fb_t = c(_mel_bank().T)
        self.half = _half_band()
        w1, w2 = t["trunk.sub.0.weight"], t["trunk.sub.2.weight"]          # [out, in, 3]
        self.conv1 = (c(w1.transpose(2, 1, 0).reshape(-1, w1.shape[0])), t["trunk.sub.0.bias"])
        self.conv2 = (c(w2.transpose(2, 1, 0).reshape(-1, w2.shape[0])), t["trunk.sub.2.bias"])
        self.d = w1.shape[0]
        self.heads = 4
        self.dh = self.d // self.heads
        self.ctx = 60                                                       # frames a layer sees back: 1.2 s
        self.blocks = []
        i = 0
        while f"trunk.blocks.{i}.n1.weight" in t:
            p = f"trunk.blocks.{i}."
            self.blocks.append({
                "n1": (t[p + "n1.weight"], t[p + "n1.bias"]), "n2": (t[p + "n2.weight"], t[p + "n2.bias"]),
                "in": (c(t[p + "attn.in_proj_weight"].T), t[p + "attn.in_proj_bias"]),
                "out": (c(t[p + "attn.out_proj.weight"].T), t[p + "attn.out_proj.bias"]),
                "ff1": (c(t[p + "ff.0.weight"].T), t[p + "ff.0.bias"]),
                "ff2": (c(t[p + "ff.3.weight"].T), t[p + "ff.3.bias"])})
            i += 1
        self.norm = (t["trunk.norm.weight"], t["trunk.norm.bias"])
        self.slopes = np.array([2 ** (-8 * (h + 1) / self.heads) for h in range(self.heads)], np.float32)
        lin = lambda name: (c(t[name + ".weight"].T), t[name + ".bias"])    # noqa: E731
        self.ln = (t["head.ln.weight"], t["head.ln.bias"])
        self.fc1, self.eot = lin("head.fc1"), lin("head.eot")
        self.aln = (t["head.aln.weight"], t["head.aln.bias"])
        self.a1, self.a2 = lin("head.a1"), lin("head.a2")
        self.fc2, self.fc3 = lin("head.fc2"), lin("head.fc3")
        self.int_fc2, self.int_fc3 = lin("head_int.fc2"), lin("head_int.fc3")
        self.cal = [float(v) for v in t["head.cal"]]
        self.int_cal = [float(v) for v in t["head_int.cal"]]
        self.rest_width = self.fc2[0].shape[0] - self.fc1[0].shape[1]       # 11 activity lags, 11 claim lags, a flag
        if self.rest_width != 2 * len(LAGS) + 1:
            raise RuntimeError("turn model: the weights file does not have the layout this code computes")
        # where each frame of a step reads the other side's activity in a history of HIST_REST frames
        self.rest_len = max(LAGS) + FRAMES
        self.rest_idx = (self.rest_len - FRAMES + np.arange(FRAMES))[:, None] - np.array(LAGS)[None, :]

    def stream(self):
        return TurnStream(self)

    # ---- the sound ------------------------------------------------------------------------------------------

    def bandlimit(self, x):
        """16 kHz to 8 kHz and back: nothing above 4 kHz is left. The sound outside x counts as zero."""
        np = self.np
        low = np.convolve(x, self.half, "same")[::2]
        up = np.zeros(2 * len(low))
        up[::2] = low
        return (np.convolve(up, 2.0 * self.half, "same")[:len(x)]).astype(np.float32)

    def logmel(self, x):
        """[frames, 80] of x, whose first N_FFT - HOP samples are the sound before the first frame."""
        np = self.np
        n = (len(x) - N_FFT) // HOP + 1
        frames = np.lib.stride_tricks.as_strided(x, (n, N_FFT), (x.strides[0] * HOP, x.strides[0]))
        spec = np.abs(np.fft.rfft(frames * self.window, axis=1)).astype(np.float32) ** 2
        return (np.log(np.maximum(spec @ self.fb_t, 1e-10)) + 10.0) / 5.0

    @staticmethod
    def _ln(x, wb):
        m = x.mean(-1, keepdims=True)
        v = ((x - m) ** 2).mean(-1, keepdims=True)
        return (x - m) / (v + 1e-5) ** 0.5 * wb[0] + wb[1]

    # ---- one step -------------------------------------------------------------------------------------------

    def new_state(self):
        np = self.np
        z = lambda *shape: np.zeros(shape, np.float32)      # noqa: E731
        layers = len(self.blocks)
        return {"tail": z(HIST), "conv1": z(2, N_MELS), "conv2": z(2, self.d),
                "k": z(layers, self.heads, self.ctx, self.dh), "v": z(layers, self.heads, self.ctx, self.dh),
                "seen": 0, "h6": z(60, self.d), "rest": z(self.rest_len)}

    def step(self, st, seg, rest=0.0):
        """One 160 ms step from the state st. Returns ({output: 8 values}, the state after it); st is left as it was.
        rest: the other side's activity during the step, 0 to 1 (here: is the reply being played)."""
        np, mm = self.np, self.mm
        win = np.concatenate([st["tail"], seg])
        tail = win[-HIST:]
        mel = self.logmel(np.ascontiguousarray(self.bandlimit(win)[-(N_FFT - HOP + STEP):]))     # [16, 80]
        x1 = np.concatenate([st["conv1"], mel])                                                   # [18, 80]
        cols = np.concatenate([x1[0:16], x1[1:17], x1[2:18]], 1)
        y1 = _gelu(mm(cols, self.conv1[0]) + self.conv1[1])                                          # [16, d]
        x2 = np.concatenate([st["conv2"], y1])                                                    # [18, d]
        cols = np.concatenate([x2[0:16:2], x2[1:17:2], x2[2:18:2]], 1)
        x = _gelu(mm(cols, self.conv2[0]) + self.conv2[1])                                           # [8, d]
        n, H, dh, W = FRAMES, self.heads, self.dh, self.ctx
        # a frame sees itself and the W - 1 frames before it, nearer ones more; frames before the start are not there
        dist = (W + np.arange(n))[:, None] - np.arange(W + n)[None, :]
        ok = (dist >= 0) & (dist < W) & (np.arange(W + n)[None, :] >= W - st["seen"])
        bias = np.where(ok[None], -self.slopes[:, None, None] * dist[None], -np.inf).astype(np.float32)
        new_k, new_v, taps = [], [], []
        for li, b in enumerate(self.blocks):
            qkv = (mm(self._ln(x, b["n1"]), b["in"][0]) + b["in"][1]).reshape(n, 3, H, dh).transpose(1, 2, 0, 3)
            K = np.concatenate([st["k"][li], qkv[1]], 1)                                          # [H, W + n, dh]
            V = np.concatenate([st["v"][li], qkv[2]], 1)
            att = qkv[0] @ K.transpose(0, 2, 1) / math.sqrt(dh) + bias
            att = np.exp(att - att.max(-1, keepdims=True))
            att /= att.sum(-1, keepdims=True)
            o = (att @ V).transpose(1, 0, 2).reshape(n, self.d)
            x = x + mm(o, b["out"][0]) + b["out"][1]
            x = x + mm(_gelu(mm(self._ln(x, b["n2"]), b["ff1"][0]) + b["ff1"][1]), b["ff2"][0]) + b["ff2"][1]
            if li == len(self.blocks) - 1:
                x = self._ln(x, self.norm)
            taps.append(x)
            new_k.append(K[:, -W:])
            new_v.append(V[:, -W:])
        h6 = np.concatenate([st["h6"], taps[5]])
        cs = np.cumsum(h6, 0, dtype=np.float64)
        pooled = ((cs[50:50 + n] - cs[0:n]) / 50).astype(np.float32)     # the mean of the frames 1.2 s to 0.2 s back
        feat = np.concatenate([taps[1], taps[3], taps[5], pooled], 1)                             # [8, 1024]
        h = _gelu(mm(self._ln(feat, self.ln), self.fc1[0]) + self.fc1[1])
        act = _gelu(mm(self._ln(np.concatenate([feat[:, :self.d], h], 1), self.aln), self.a1[0]) + self.a1[1])
        vad = (mm(act, self.a2[0]) + self.a2[1])[:, 0]
        eot0 = (mm(h, self.eot[0]) + self.eot[1])[:, 0]
        rest_hist = np.concatenate([st["rest"][n:], np.full(n, rest, np.float32)])
        r = np.zeros((n, self.rest_width), np.float32)
        hr0 = np.concatenate([h, r], 1)
        r[:, :len(LAGS)] = rest_hist[self.rest_idx]
        r[:, -1] = 1.0
        hr1 = np.concatenate([h, r], 1)
        mlp = lambda v, a, b: mm(_gelu(mm(v, a[0]) + a[1]), b[0]) + b[1]       # noqa: E731
        out = {"vad": _sigmoid(vad), "eot": _sigmoid(eot0),
               "eot_rest": _sigmoid(self.cal[0] * (eot0 + mlp(hr1, self.fc2, self.fc3)[:, 0]) + self.cal[1]),
               "int": _sigmoid(self.int_cal[2] * mlp(hr0, self.int_fc2, self.int_fc3)[:, 1] + self.int_cal[3]),
               "int_rest": _sigmoid(self.int_cal[2] * mlp(hr1, self.int_fc2, self.int_fc3)[:, 1] + self.int_cal[3])}
        new = {"tail": tail, "conv1": x1[-2:], "conv2": x2[-2:], "k": np.stack(new_k), "v": np.stack(new_v),
               "seen": min(W, st["seen"] + n), "h6": h6[-60:], "rest": rest_hist}
        return out, new


class TurnStream:
    """The model's values for one caller. feed() takes 16-bit mono PCM at 16 kHz in pieces of any size."""

    def __init__(self, model):
        self.model = model
        self.np = model.np
        self.reset()

    def reset(self):
        self.state = self.model.new_state()
        self.pending = self.np.zeros(0, self.np.float32)
        self.last = None                # the values of the last finished 20 ms frame
        self.steps = 0

    @property
    def fed(self):
        """Samples fed so far."""
        return self.steps * STEP + len(self.pending)

    def feed(self, pcm, rest=0.0):
        """Returns a list of {output: value}, one for every 20 ms frame finished by a full step."""
        np = self.np
        self.pending = np.concatenate([self.pending, np.frombuffer(pcm, "<i2").astype(np.float32) / 32768.0])
        frames = []
        while len(self.pending) >= STEP:
            out, self.state = self.model.step(self.state, self.pending[:STEP], rest)
            self.pending = self.pending[STEP:]
            self.steps += 1
            frames.extend({k: float(out[k][i]) for k in OUTPUTS} for i in range(FRAMES))
        if frames:
            self.last = frames[-1]
        return frames

    def now(self, rest=0.0):
        """The values at the end of the sound fed so far, to the last full 20 ms: the step that is still filling up is
        computed on a copy of the state with silence in place of the sound that has not come. None before any sound."""
        np = self.np
        n = len(self.pending) // FRAME
        if n == 0:
            return self.last
        seg = np.concatenate([self.pending, np.zeros(STEP - len(self.pending), np.float32)])
        out, _ = self.model.step(self.state, seg, rest)
        return {k: float(out[k][n - 1]) for k in OUTPUTS}


def load_turn_model(path=None, log=print):
    """The model, or None (with a line that says why) when it cannot be used: the ear input then works without it."""
    try:
        return TurnModel(path)
    except Exception as exc:      # the file is missing or is another file, or NumPy is
        log(f"turn model: not used ({exc})")
        return None


def fetch(path=None, log=print):
    """Get the pinned weights file from Hugging Face. Only this command reaches out; the server never does."""
    import urllib.request
    path = path or TURN_MODEL
    if os.path.exists(path) and sha256_of(path) == TURN_SHA256:
        log(f"{path}: already here, SHA-256 ok")
        return 0
    log(f"getting {TURN_URL}")
    tmp = path + ".part"
    req = urllib.request.Request(TURN_URL, headers={"User-Agent": "duplex-turn-fetch"})
    with urllib.request.urlopen(req, timeout=60) as r, open(tmp, "wb") as f:
        for block in iter(lambda: r.read(1 << 20), b""):
            f.write(block)
    digest = sha256_of(tmp)
    if digest != TURN_SHA256:
        os.unlink(tmp)
        log(f"the file that came is not the pinned one (SHA-256 {digest}); nothing was kept")
        return 1
    os.replace(tmp, path)
    log(f"{path}: {os.path.getsize(path)} bytes, SHA-256 ok")
    return 0
