"""Latency harness and barge-in checks for the duplex endpoint.

Clips are 16 kHz 16-bit mono WAV. They are streamed in real time, 20 ms per frame, followed by silence,
the way a microphone would be.
"""

import asyncio
import json
import statistics
import time
import wave

import aiohttp

FRAME_MS = 20


def read_wav(path):
    with wave.open(path) as w:
        if w.getframerate() != 16000 or w.getnchannels() != 1 or w.getsampwidth() != 2:
            raise ValueError(f"{path}: need 16 kHz mono 16-bit")
        return w.readframes(w.getnframes())


def trim_end(pcm, threshold=300):
    """Index (in samples) just after the last sample louder than threshold: the acoustic end of speech."""
    import array
    a = array.array("h", pcm)
    for i in range(len(a) - 1, -1, -1):
        if abs(a[i]) > threshold:
            return i + 1
    return len(a)


def pct(values, p):
    if not values:
        return None
    v = sorted(values)
    k = (len(v) - 1) * p / 100.0
    lo = int(k)
    hi = min(lo + 1, len(v) - 1)
    return v[lo] + (v[hi] - v[lo]) * (k - lo)


class Client:
    def __init__(self, ws):
        self.ws = ws
        self.events = []
        self.audio_bytes = 0
        self.first_audio_at = None
        self.first_speech_audio_at = None
        self.reader = asyncio.create_task(self._read())
        self.changed = asyncio.Event()

    async def _read(self):
        async for msg in self.ws:
            now = time.monotonic()
            if msg.type == aiohttp.WSMsgType.BINARY:
                self.audio_bytes += len(msg.data)
                if self.first_audio_at is None:
                    self.first_audio_at = now
                self.changed.set()
                continue
            if msg.type != aiohttp.WSMsgType.TEXT:
                break
            ev = json.loads(msg.data)
            ev["_at"] = now
            self.events.append(ev)
            self.changed.set()

    async def wait_for(self, pred, timeout):
        end = time.monotonic() + timeout
        while True:
            for ev in self.events:
                if pred(ev):
                    return ev
            left = end - time.monotonic()
            if left <= 0:
                return None
            self.changed.clear()
            try:
                await asyncio.wait_for(self.changed.wait(), left)
            except asyncio.TimeoutError:
                return None

    async def stream(self, pcm, tail_s=2.0, on_frame=None):
        """Send pcm then tail_s of silence in real time. Returns the monotonic time the last sample went out."""
        rate = 16000
        step = rate * 2 * FRAME_MS // 1000
        silence = b"\0" * int(rate * 2 * tail_s)
        data = pcm + silence
        t0 = time.monotonic()
        end_of_clip = None
        for i in range(0, len(data), step):
            self.ws_send = self.ws.send_bytes(data[i:i + step])
            await self.ws_send
            if end_of_clip is None and i + step >= len(pcm):
                end_of_clip = time.monotonic()
            if on_frame:
                await on_frame(i)
            await asyncio.sleep(max(0, t0 + (i + step) / (rate * 2) - time.monotonic()))
        return end_of_clip

    async def stream_silence_until(self, pred, timeout):
        step = 16000 * 2 * FRAME_MS // 1000
        end = time.monotonic() + timeout
        while time.monotonic() < end:
            hit = next((e for e in self.events if pred(e)), None)
            if hit:
                return hit
            await self.ws.send_bytes(b"\0" * step)
            await asyncio.sleep(FRAME_MS / 1000.0)
        return None


def stage_options(args):
    """The ear input's detector and times a run asks for, as fields of the start message."""
    out = {}
    if getattr(args, "vad", None):
        out["vad"] = args.vad
    for key in ("min_silence_ms", "hold_ms"):
        if getattr(args, key, None) is not None:
            out[key] = getattr(args, key)
    return out


async def one_turn(url, clip, fillers, input_name=None, stage=None):
    pcm = read_wav(clip)
    speech_end_sample = trim_end(pcm)
    async with aiohttp.ClientSession() as http:
        async with http.ws_connect(url, max_msg_size=4 * 1024 * 1024) as ws:
            c = Client(ws)
            start_msg = {"type": "start", "fillers": fillers}
            if input_name:
                start_msg["input"] = input_name
            start_msg.update(stage or {})
            await ws.send_str(json.dumps(start_msg))
            await c.wait_for(lambda e: e["type"] == "ready", 10)
            # time of the acoustic end of speech on the wall clock, from when the clip started going out
            step = 16000 * 2 * FRAME_MS // 1000
            t_start = time.monotonic()
            end_task = asyncio.create_task(c.stream(pcm, tail_s=0))
            # keep silence going until the reply is done, so the audio clock runs on
            await end_task
            t_clip_end = time.monotonic()
            t_eos = t_start + speech_end_sample / 16000.0

            done = None
            end = time.monotonic() + 60
            step_s = FRAME_MS / 1000.0
            while time.monotonic() < end:
                done = next((e for e in c.events if e["type"] in ("reply_done", "error")), None)
                if done:
                    break
                await ws.send_bytes(b"\0" * step)
                await asyncio.sleep(step_s)
            # an utterance that pauses can stop more than once (ear input): the reply follows its last final
            finals = [e for e in c.events if e["type"] == "transcript" and e.get("final")]
            final = finals[-1] if finals else None
            after = [e for e in c.events if final is None or e["_at"] >= final["_at"]]
            begin = next((e for e in after if e["type"] == "audio_begin" and e.get("kind") == "speech"), None)
            filler = next((e for e in after if e["type"] == "audio_begin" and e.get("kind") == "filler"), None)
            first_delta = next((e for e in after if e["type"] == "reply_delta"), None)
            stops = [e for e in c.events if e["type"] == "speech_stopped"]
            res = {"clip": clip, "transcript": final and final.get("text"),
                   "reply": done and done.get("text"), "error": done is None or done["type"] == "error"}
            res["stops"] = len(stops)
            res["resumed"] = sum(1 for e in c.events if e["type"] == "speech_resumed")
            if stops:
                # when the detector said the speech had ended, after its acoustic end
                res["eos_to_stop_ms"] = round((stops[-1]["_at"] - t_eos) * 1000)
            if final:
                res["eos_to_final_ms"] = round((final["_at"] - t_eos) * 1000)
                res["server_stop_event_after_end_ms"] = final.get("stop_event_after_end_ms")
                res["server_final_after_end_ms"] = final.get("final_after_end_ms")
            if first_delta:
                res["eos_to_first_token_ms"] = round((first_delta["_at"] - t_eos) * 1000)
            if final and first_delta:
                res["final_to_first_token_ms"] = round((first_delta["_at"] - final["_at"]) * 1000)
            if final and begin:
                res["final_to_first_audio_ms"] = round((begin["_at"] - final["_at"]) * 1000)
            if done is None or done["type"] == "error":
                res["events"] = [e["type"] for e in c.events]
                if done is not None:
                    res["error_message"] = done.get("message")
            if begin:
                res["eos_to_first_audio_ms"] = round((begin["_at"] - t_eos) * 1000)
                res["server_timing"] = begin.get("timing")
            if filler:
                res["eos_to_first_filler_ms"] = round((filler["_at"] - t_eos) * 1000)
            if c.first_audio_at:
                res["eos_to_first_audio_byte_ms"] = round((c.first_audio_at - t_eos) * 1000)
            res["clip_end_to_eos_ms"] = round((t_clip_end - t_eos) * 1000)
            res["partials"] = [e.get("text") for e in c.events if e["type"] == "transcript" and not e.get("final")]
            res["speculate_events"] = [{k: v for k, v in e.items() if k != "_at"} for e in c.events if e["type"] == "speculate"]
            # when partials, the stop event, speculation and the final arrived, ms after the acoustic end of speech
            res["timeline"] = [[round((e["_at"] - t_eos) * 1000), e["type"],
                               (e.get("state", "") + " " + e.get("text", "")).strip() if e["type"] != "speech_stopped" else ""]
                              for e in c.events
                              if e["type"] in ("speech_stopped", "speculate") or
                              (e["type"] == "transcript")]
            res["filler_played"] = filler is not None
            if done and isinstance(done.get("timing"), dict):
                t = done["timing"]
                for k in ("spec", "spec_text", "request_started_before_final_ms", "finish_reason",
                          "completion_tokens", "final_to_first_reasoning_ms"):
                    if k in t:
                        res[k] = t[k]
            res["empty_reply"] = not (done and (done.get("text") or "").strip())
            c.reader.cancel()
            return res


def summarize(results, key):
    vals = [r[key] for r in results if isinstance(r.get(key), (int, float))]
    if not vals:
        return "n/a"
    return (f"n={len(vals)} p50={pct(vals, 50):.0f} p99={pct(vals, 99):.0f} "
            f"min={min(vals)} max={max(vals)} mean={statistics.mean(vals):.0f}")


async def latency(args):
    results = []
    for i in range(args.repeat):
        for clip in args.clips:
            r = await one_turn(args.url, clip, args.fillers, getattr(args, "input", None), stage_options(args))
            results.append(r)
            print(json.dumps(r), flush=True)
    print()
    print(f"fillers {'on' if args.fillers else 'off'}")
    print(f"turns={len(results)} failed={sum(1 for r in results if r['error'])} "
          f"empty_replies={sum(1 for r in results if r.get('empty_reply'))} "
          f"fillers_played={sum(1 for r in results if r.get('filler_played'))}")
    specs = {}
    for r in results:
        specs[r.get("spec", "none")] = specs.get(r.get("spec", "none"), 0) + 1
    print(f"speculation {specs}")
    print(f"stops per turn {[r.get('stops') for r in results]}")
    for key in ("eos_to_stop_ms", "eos_to_final_ms", "final_to_first_token_ms", "eos_to_first_token_ms",
                "final_to_first_audio_ms", "eos_to_first_audio_ms",
                "eos_to_first_audio_byte_ms", "eos_to_first_filler_ms"):
        print(f"{key:28s} {summarize(results, key)}")
    if args.json:
        with open(args.json, "w") as f:
            json.dump(results, f, indent=1)
    return 0


async def barge(args):
    """Ask a question, then while the reply plays send a backchannel or an interruption."""
    q = read_wav(args.question)
    report = []
    cases = [("backchannel", p) for p in args.backchannel] + [("interrupt", p) for p in args.interrupt]
    for kind, clip in cases:
        other = read_wav(clip)
        async with aiohttp.ClientSession() as http:
            async with http.ws_connect(args.url, max_msg_size=4 * 1024 * 1024) as ws:
                c = Client(ws)
                bstart = {"type": "start"}
                if getattr(args, "input", None):
                    bstart["input"] = args.input
                bstart.update(stage_options(args))
                await ws.send_str(json.dumps(bstart))
                await c.wait_for(lambda e: e["type"] == "ready", 10)
                await c.stream(q, tail_s=0)
                # silence until the reply's first speech audio, then 300 ms more of playback
                begin = await c.stream_silence_until(
                    lambda e: e["type"] == "audio_begin" and e.get("kind") == "speech", 30)
                if not begin:
                    report.append({"kind": kind, "clip": clip, "error": "no reply audio"})
                    continue
                await c.stream(b"", tail_s=0.3)
                before = len(c.events)
                t_inj = time.monotonic()
                await c.stream(other, tail_s=0)
                t_inj_end = time.monotonic()
                # keep listening for a while
                await c.stream_silence_until(lambda e: False, 6.0)
                after = c.events[before:]
                interrupted = next((e for e in after if e["type"] == "interrupted"), None)
                backch = next((e for e in after if e["type"] == "backchannel"), None)
                finals = [e.get("text") for e in after if e["type"] == "transcript" and e.get("final")]
                clear = next((e for e in after if e["type"] == "audio_clear"), None)
                row = {"kind": kind, "clip": clip.split("/")[-1], "heard": finals,
                       "speech_events": [e["type"] for e in after
                                         if e["type"] in ("speech_started", "speech_stopped", "speech_resumed")],
                       "interrupted": bool(interrupted), "interrupted_by": interrupted and interrupted.get("by"),
                       "backchannel": bool(backch), "audio_clear": bool(clear),
                       "second_reply": [e.get("text") for e in after if e["type"] == "reply_done"]}
                if interrupted:
                    row["interrupt_after_injection_start_ms"] = round((interrupted["_at"] - t_inj) * 1000)
                report.append(row)
                print(json.dumps(row), flush=True)
                c.reader.cancel()
    ok = all((r["kind"] == "backchannel" and r.get("backchannel") and not r.get("interrupted")) or
             (r["kind"] == "interrupt" and r.get("interrupted")) for r in report)
    print("all as expected" if ok else "some cases not as expected")
    times = [r["interrupt_after_injection_start_ms"] for r in report if "interrupt_after_injection_start_ms" in r]
    if times:
        print(f"interrupt after the start of the interrupting clip, ms: {times}")
    if getattr(args, "json", None):
        with open(args.json, "w") as f:
            json.dump(report, f, indent=1)
    return 0 if ok else 1


def vad_report(args):
    """Where a detector hears speech in each clip, with the ear input's rule for stops, without any server."""
    from .inputs import EarInput, Endpointer
    from .vad import make_vad
    for clip in args.clips:
        pcm = read_wav(clip)
        vad = make_vad(args.vad)
        d = dict(EarInput.DEFAULTS[args.vad])
        if args.min_silence_ms is not None:
            d["min_silence_ms"] = args.min_silence_ms
        if args.hold_ms is not None:
            d["hold_ms"] = args.hold_ms
        ep = Endpointer(vad.frame_ms, vad.on, vad.off, pre_roll_bytes=10240, **d)
        out = []
        for frame, level in vad.feed(pcm + b"\0" * 64000):
            for act in ep.frame(frame, level):
                if act[0] == "event":
                    ev = act[1]
                    out.append(f"{ev['type'].replace('speech_', '')} {ev.get('audio_ms', ev.get('speech_ms'))}"
                               f"@{round(ep.t_ms)}")
                elif act[0] == "end" and not act[5]:
                    out.append(f"sealed@{round(ep.t_ms)}")
        print(f"{clip.split('/')[-1]:20s} {len(pcm) // 32:5d} ms, speech ends {trim_end(pcm) // 16:5d}: {', '.join(out) or 'no speech'}")
    return 0
