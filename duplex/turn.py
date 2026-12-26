"""Turn-taking for the ear input: when the caller has finished, and when speech during a reply takes the floor.

The ear input's own rule (duplex/inputs.py, Endpointer) knows only speech and silence from Silero VAD: a stop after a
short silence, and a barge-in when speech during a reply has gone on long enough. That ends a turn at a pause for
thought, and it takes a run of listening sounds ("yeah, yeah, mm-hm, right") for an interruption.

With the turn model (duplex/turn_model.py, turn-1-mini v2 on the CPU) the same rule is asked two more questions:

    End of turn.   When the silence has lasted min_silence_ms, the model's end-of-turn score for the sound so far says
                   how much longer to wait: not at all at `eot` or above, up to `wait_ms` at zero, and in between in
                   proportion. The highest score of the pause counts (the score sinks again once the model's 1.2 s of
                   memory holds only silence). An utterance shorter than `floor_ms` is not asked about: the model's
                   score means something only for a speaker who has held the floor.

    Interruption.  In the first `int_window_ms` of speech the model's interruption score is watched. At `int` or above
                   the event "speech_interrupt" goes out at once: the session stops the reply without waiting for the
                   barge-in time. Optionally (`int_low`, off by default): if the score has stayed under `int_low`
                   when the barge-in time comes, the speech is taken for listening sounds and may go on until
                   `barge_ms` before it interrupts by its length.
                   Only speech heard while the reply is being played is judged; the rest goes by the barge-in time.

Without the model none of this is used, and the ear input works exactly as before: TurnEndpointer is only made when a
model was loaded, and the session treats "speech_interrupt" as one more event that may or may not come.

The thresholds are settings, not constants of the code: `--turn-*` on the server, `turn_*` in a start message.
"""

import dataclasses
import os

from .inputs import Endpointer
from .turn_model import FRAME, RATE, STEP, TURN_MODEL, load_turn_model

FRAME_MS = FRAME * 1000 // RATE


@dataclasses.dataclass
class TurnConfig:
    # The model card's thresholds for one caller and an agent (config.json of p99lab/turn-1-mini, v2):
    eot: float = 0.36             # end of turn from the caller's sound alone ("single_eot")
    int: float = 0.70             # interruption, given the agent's playback ("rest_int")
    floor_ms: int = 1000          # the card's rule: a speaker holds the floor after 1.0 s of speech
    int_window_ms: int = 1000     # the card's rule: an interruption is judged in the first 1.0 s of a new sound
    # Ours:
    wait_ms: int = 1600           # the longest silence waited for a caller the model hears as not finished
    # Off unless int_low is set. On synthetic clips the score did not tell a run of listening sounds ("mm-hm. yeah.
    # uh-huh.", peaks 0.31 to 0.68) from every interruption ("stop, stop, that's enough": 0.33), so no value is a
    # safe default; try one on real calls (duplex/models/README.md has the numbers).
    int_low: float = 0.0          # under this the speech is taken for listening sounds until barge_ms
    barge_ms: int = 2200          # speech taken for listening sounds interrupts after all when it has lasted this long

    KEYS = ("eot", "int", "int_low", "wait_ms", "barge_ms", "floor_ms", "int_window_ms")

    def with_overrides(self, values, prefix="turn_"):
        """A copy with the numbers of `values` (a start message or parsed arguments) that are named <prefix><key>."""
        changes = {}
        for key in self.KEYS:
            v = values.get(prefix + key)
            if isinstance(v, (int, float)) and not isinstance(v, bool):
                changes[key] = type(getattr(self, key))(v)
        return dataclasses.replace(self, **changes)

    def describe(self):
        return {k: getattr(self, k) for k in self.KEYS}


class TurnEndpointer(Endpointer):
    """The ear input's Endpointer, asking the turn model. Same frames in, same actions out, and one more event:
        {"type": "speech_interrupt", "item": str, "score": float, "speech_ms": int}
    """

    def __init__(self, *args, stream, cfg=None, playing=None, **kw):
        super().__init__(*args, **kw)
        self.stream = stream
        self.cfg = cfg or TurnConfig()
        self.playing = playing or (lambda: False)      # is the reply being played: the model's "other side"
        self.model_ms = 0                              # end of the model's last finished 20 ms frame
        self.recent = []                               # (end ms, interruption score) of the last frames heard
                                                       # while the reply was playing
        self.int_until = 0.0                           # the interruption score is watched up to here
        self.int_peak = None                           # its highest value in the current item; None: not judged
        self.int_sent = False
        self.pause = None                              # (where the pause began, highest end-of-turn score in it)
        self.asked_at = None                           # the sound the end-of-turn score was last computed for
        self.last_eot = None

    def reset_turn(self):
        self.stream.reset()

    # ---- interruption ----------------------------------------------------------------------------------------

    def _watch(self, acts, onset_ms):
        self.int_until = onset_ms + self.cfg.int_window_ms
        for end_ms, score in self.recent:
            if end_ms > onset_ms:
                self._score(acts, end_ms, score)

    def _score(self, acts, end_ms, score):
        if self.item is None or end_ms - FRAME_MS >= self.int_until:
            return
        self.int_peak = max(self.int_peak or 0.0, score)
        if score >= self.cfg.int and not self.int_sent:
            self.int_sent = True
            acts.append(("event", {"type": "speech_interrupt", "item": self.item, "score": round(score, 3),
                                   "speech_ms": round(max(0.0, end_ms - self.start_ms))}))

    def _barge_ms(self):
        if self.cfg.int_low > 0 and self.int_peak is not None and self.int_peak < self.cfg.int_low:
            return max(self.cfg.barge_ms, self.barge_interrupt_ms)
        return self.barge_interrupt_ms

    # ---- end of turn -----------------------------------------------------------------------------------------

    def _may_stop(self, silence_ms):
        cfg = self.cfg
        if self.last_voiced_ms - self.start_ms < cfg.floor_ms:
            return True
        if self.pause is None or self.pause[0] != self.silence_from:
            self.pause = (self.silence_from, 0.0)
            self.asked_at = None
        # the score for the sound up to now; asked again when another 60 ms of sound have come
        fed = self.stream.fed
        if self.asked_at is None or fed - self.asked_at >= 3 * FRAME:
            self.asked_at = fed
            now = self.stream.now(1.0 if self.playing() else 0.0)
            if now is not None:
                self.last_eot = now["eot"]
                self.pause = (self.pause[0], max(self.pause[1], now["eot"]))
        short = max(0.0, 1.0 - self.pause[1] / cfg.eot) if cfg.eot > 0 else 0.0
        need = self.min_silence_ms + max(0.0, cfg.wait_ms - self.min_silence_ms) * short
        return silence_ms >= need

    # ---- frames ----------------------------------------------------------------------------------------------

    def frame(self, pcm, level):
        playing = self.playing()
        scores = self.stream.feed(pcm, 1.0 if playing else 0.0)
        acts = super().frame(pcm, level)
        for act in acts:
            if act[0] != "event":
                continue
            kind = act[1]["type"]
            if kind == "speech_started":
                self.int_peak, self.int_sent = None, False
                self._watch(acts, act[1]["audio_ms"])
                break
            if kind == "speech_resumed":
                self._watch(acts, act[1]["audio_ms"])      # a new sound of the same item is judged anew
                break
        for s in scores:
            self.model_ms += FRAME_MS
            if not playing:
                continue      # the score is for speech against the reply; with nothing playing it is not judged
            self.recent.append((self.model_ms, s["int_rest"]))
            if self.state == "speech":      # not in the hold after a stop: speech that goes on is judged anew
                self._score(acts, self.model_ms, s["int_rest"])
        keep = (self.cfg.int_window_ms + 2 * STEP * 1000 // RATE) // FRAME_MS
        del self.recent[:-keep]
        return acts


# ---- the server's side: arguments, the model, what a session gets -----------------------------------------------

def add_arguments(p):
    d = TurnConfig()
    p.add_argument("--turn-model", default="auto", metavar="auto|off|FILE",
                   help="--input ear: the turn model (turn-1-mini v2 on the CPU). auto: duplex/models/"
                        "turn-1-mini-v2.safetensors if it is there (python3 -m duplex turn fetch gets it), otherwise "
                        "the ear input's own pause rule; off: never; FILE: that file, and fail without it")
    p.add_argument("--turn-eot", type=float, default=None,
                   help=f"end-of-turn score at which a silence ends the turn at once (default {d.eot})")
    p.add_argument("--turn-wait-ms", type=int, default=None,
                   help=f"the longest silence waited for a caller the model hears as not finished (default {d.wait_ms})")
    p.add_argument("--turn-int", type=float, default=None,
                   help=f"interruption score at which speech during a reply stops it at once (default {d.int})")
    p.add_argument("--turn-int-low", type=float, default=None,
                   help="speech during a reply whose interruption score stays under this is taken for listening "
                        "sounds until --turn-barge-ms (default 0: off)")
    p.add_argument("--turn-barge-ms", type=int, default=None,
                   help=f"with --turn-int-low: such speech interrupts after this long (default {d.barge_ms})")


def from_args(args):
    """The server's turn settings: {"model": auto|off|FILE, "config": TurnConfig}."""
    return {"model": args.turn_model, "config": TurnConfig().with_overrides(vars(args))}


def load(settings, log=print):
    """The model for the server's settings, or None. A file that was named must be there; with auto it may be missing."""
    choice = (settings or {}).get("model", "auto")
    if choice == "off":
        return None
    if choice == "auto":
        if not os.path.exists(TURN_MODEL):
            log(f"turn model: {TURN_MODEL} is not there; the ear input uses its own pause rule "
                f"(python3 -m duplex turn fetch gets the file)")
            return None
        model = load_turn_model(TURN_MODEL, log)
    else:
        from .turn_model import TurnModel
        model = TurnModel(choice, check_sha256=os.path.abspath(choice) == TURN_MODEL)
    if model is not None:
        log(f"turn model: {model.name}, {model.parameters} parameters, on the CPU ({model.product})")
    return model


def stage_kw(model, settings, start):
    """What the ear input of one call gets: nothing without a model, or when the start message says "turn": false."""
    if model is None or start.get("turn") is False:
        return {}
    cfg = (settings or {}).get("config") or TurnConfig()
    return {"turn": model, "turn_cfg": cfg.with_overrides(start)}


def describe(model, settings):
    if model is None:
        return {"model": None}
    return {"model": model.name, "file": model.path, "parameters": model.parameters,
            **((settings or {}).get("config") or TurnConfig()).describe()}


# ---- python3 -m duplex turn ... ---------------------------------------------------------------------------------

def add_command(sub):
    t = sub.add_parser("turn", help="the turn model: get its weights file, time it, or see what it hears in clips")
    t.add_argument("action", choices=("fetch", "bench", "show"),
                   help="fetch: download the pinned weights file once (the only thing here that uses the network); "
                        "bench: CPU time of a step on this machine; show: the events of clips with and without it")
    t.add_argument("clips", nargs="*", help="show: WAVE files, 16 kHz mono 16-bit")
    t.add_argument("--file", default=None, help="the weights file (default duplex/models/turn-1-mini-v2.safetensors)")
    t.add_argument("--playing", action="store_true", help="show: as if a reply were being played the whole time")
    t.add_argument("--seconds", type=float, default=60.0, help="bench: seconds of sound to run (default 60)")
    for key in TurnConfig.KEYS:
        kind = type(getattr(TurnConfig(), key))
        t.add_argument("--turn-" + key.replace("_", "-"), dest="turn_" + key, type=kind, default=None,
                       help=f"show: this setting (default {getattr(TurnConfig(), key)})")


def run(args):
    from . import turn_model
    if args.action == "fetch":
        return turn_model.fetch(args.file)
    model = turn_model.TurnModel(args.file, check_sha256=args.file is None)
    if args.action == "bench":
        return bench(model, args.seconds)
    return show(model, args)


def bench(model, seconds=60.0):
    """CPU time of the model on this machine, one stream, on noise (the work does not depend on the sound)."""
    import time
    import numpy as np
    from .harness import pct
    from .vad import SileroVad
    rng = np.random.default_rng(0)
    pcm = (rng.standard_normal(int(seconds * RATE)) * 2000).astype("<i2").tobytes()
    step_bytes = STEP * 2
    stream = model.stream()
    steps, nows = [], []
    for i in range(0, len(pcm) - step_bytes + 1, step_bytes):
        t = time.perf_counter()
        stream.feed(pcm[i:i + step_bytes])
        steps.append((time.perf_counter() - t) * 1000)
        if (i // step_bytes) % 4 == 0:        # the score in the middle of a step, as a pause asks for it
            stream.pending = np.zeros(STEP // 2, np.float32)
            t = time.perf_counter()
            stream.now()
            nows.append((time.perf_counter() - t) * 1000)
            stream.pending = np.zeros(0, np.float32)
    vad = SileroVad()
    frames = []
    for i in range(0, min(len(pcm), 20 * RATE * 2) - vad.frame_bytes + 1, vad.frame_bytes):
        t = time.perf_counter()
        vad.feed(pcm[i:i + vad.frame_bytes])
        frames.append((time.perf_counter() - t) * 1000)
    steps, nows, frames = steps[10:], nows[3:], frames[10:]      # without the first ones, which warm things up

    def line(name, v, per_ms):
        mean = sum(v) / len(v)
        print(f"{name:34s} median {pct(v, 50):6.2f}  mean {mean:6.2f}  p95 {pct(v, 95):6.2f}  p99 {pct(v, 99):6.2f}  "
              f"max {max(v):6.2f} ms  (n={len(v)}; {mean / per_ms * 100:4.1f}% of one core)")

    print(f"{model.name}: {model.parameters} parameters, {os.path.getsize(model.path)} bytes, products by {model.product}")
    line("turn model, one 160 ms step", steps, 160)
    line("turn model, score in mid-step", nows, 60)
    line("Silero VAD, one 32 ms frame", frames, 32)
    print("(the score in mid-step is asked for every 60 ms, and only during a pause of a caller who held the floor)")
    return 0


def show(model, args):
    """The events of each clip by the ear input's own rule and with the turn model, without any server. Each clip is
    heard after two seconds of silence, as in a call that is under way (the model's scores for the very first sound
    of a stream run high); the times printed count from the clip's own beginning."""
    from .harness import read_wav, trim_end
    from .inputs import EarInput
    from .vad import make_vad
    cfg = TurnConfig().with_overrides(vars(args))
    d = dict(EarInput.DEFAULTS["silero"])
    lead = 2000
    for clip in args.clips:
        pcm = read_wav(clip)
        print(f"{clip.split('/')[-1]}: {len(pcm) // 32} ms, speech ends {trim_end(pcm) // 16}")
        for name in ("pause rule", "turn model"):
            vad = make_vad("silero")
            if name == "pause rule":
                ep = Endpointer(vad.frame_ms, vad.on, vad.off, pre_roll_bytes=10240, **d)
            else:
                ep = TurnEndpointer(vad.frame_ms, vad.on, vad.off, pre_roll_bytes=10240, stream=model.stream(),
                                    cfg=cfg, playing=lambda: args.playing, **d)
            out = []
            for frame, level in vad.feed(b"\0" * (lead * 32) + pcm + b"\0" * 96000):
                for act in ep.frame(frame, level):
                    if act[0] == "event":
                        ev = act[1]
                        note = f"({ev['score']:.2f})" if "score" in ev else ""
                        if ev["type"] == "speech_stopped" and getattr(ep, "pause", None):
                            note = f"(eot {ep.pause[1]:.2f})"
                        out.append(f"{ev['type'].replace('speech_', '')}@{round(ep.t_ms) - lead}{note}")
                    elif act[0] == "end" and not act[5]:
                        out.append(f"sealed@{round(ep.t_ms) - lead}")
            peak = getattr(ep, "int_peak", None)
            print(f"    {name}: {', '.join(out) or 'no speech'}"
                  + (f"   [interruption score up to {peak:.2f}]" if peak is not None else ""))
    return 0
