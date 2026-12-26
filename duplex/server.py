"""Duplex voice prototype: a WebSocket endpoint on 127.0.0.1:8652.

    python3 -m duplex serve [--port 8652] [--input speechcpp|ear] [--tts phonon] [--voice Harper] [--fillers]
                            [--ear-vad silero|rms] [--ear-min-silence-ms N] [--ear-hold-ms N]
                            [--turn-model auto|off|FILE] [--turn-eot X] [--turn-wait-ms N] [--turn-int X]
    python3 -m duplex turn fetch | bench | show CLIP...      (the turn model: duplex/models/README.md)

Loopback only. It has no sign-in of its own; reaching it from a phone goes through the gateway's auth later.
"""

import argparse
import asyncio
import glob
import json
import os
import sys
import wave

from aiohttp import WSMsgType, web

from . import memory
from .inputs import INPUTS, make_input
from .vad import VADS
from .llm import LLM
from .session import Session
from .stack import ModelStarter, ModelUnavailable
from .tts import TTS, make_tts, pick_voice
from . import turn

HERE = os.path.dirname(os.path.abspath(__file__))
FILLER_DIR = os.path.join(HERE, "fillers")
DEFAULT_PRESET = os.path.join(os.path.dirname(HERE), "presets", "voice.md")
LAUNCHER_DEFAULT = os.path.expanduser("~/.local/bin/qwen-stack")


def load_preset(path):
    """The voice preset: a plain text file the user can read and edit. None if path is empty."""
    if not path:
        return None
    with open(path, encoding="utf-8") as f:
        text = f.read().strip()
    return text or None


def load_fillers(directory=FILLER_DIR, rate=24000):
    out = {}
    for path in sorted(glob.glob(os.path.join(directory, "*.wav"))):
        with wave.open(path) as w:
            if w.getframerate() != rate or w.getnchannels() != 1 or w.getsampwidth() != 2:
                continue
            out[os.path.basename(path)] = w.readframes(w.getnframes())
    return out


async def duplex_ws(request):
    cfg = request.app["cfg"]
    ws = web.WebSocketResponse(max_msg_size=4 * 1024 * 1024, heartbeat=20)
    await ws.prepare(request)

    async def send_json(obj):
        await send(ws.send_str, json.dumps(obj))

    async def send_audio(pcm):
        await send(ws.send_bytes, pcm)

    async def send(write, data):
        # The phone may hang up while the model is being started or woken, before "ready". Writing then fails
        # ("Cannot write to closing transport"): the call is over, and that is not an error to report.
        if ws.closed:
            return
        try:
            await write(data)
        except ConnectionResetError:    # also aiohttp's ClientConnectionResetError
            return
        except RuntimeError:
            if not ws.closed:
                raise

    opts = dict(cfg["session"])
    start = {"type": "start"}
    # the first message may be a start message that picks stages and options
    first = await ws.receive()
    pending_audio = None
    if first.type == WSMsgType.TEXT:
        try:
            start = json.loads(first.data)
        except ValueError:
            start = {}
    elif first.type == WSMsgType.BINARY:
        pending_audio = first.data
    elif first.type in (WSMsgType.CLOSE, WSMsgType.CLOSING, WSMsgType.CLOSED):
        return ws

    try:
        # the voice the phone picked, if the voices file has it; otherwise the server's (--voice)
        tts_name = start.get("tts", cfg["tts"])
        voice = start.get("voice", cfg["voice"])
        if tts_name == "phonon":
            voice = pick_voice(voice, cfg["voice"])
        tts = make_tts(tts_name, voice=voice)
        if "fillers" in start:
            opts["fillers"] = bool(start["fillers"])
        input_name = start.get("input", cfg["input"])
        if input_name not in INPUTS:
            raise ValueError(f"unknown input stage {input_name!r}")
        # the voice detector of the ear input and its times; a start message may pick them for its session
        stage_kw = dict(cfg.get("ear") or {})
        if "vad" in start:
            if start["vad"] not in VADS:
                raise ValueError(f"unknown voice detector {start['vad']!r}")
            if start["vad"] != stage_kw.get("vad"):
                stage_kw = {"vad": start["vad"]}      # the times of one detector are not those of the other
        for key in ("min_silence_ms", "hold_ms", "min_speech_ms", "barge_interrupt_ms"):
            if isinstance(start.get(key), (int, float)) and not isinstance(start.get(key), bool):
                stage_kw[key] = start[key]
    except Exception as exc:
        await send_json({"type": "error", "message": str(exc)})
        await ws.close()
        return ws

    def input_factory(cb):
        if input_name != "ear":
            return make_input(input_name, cb, llm_url=cfg["llm"])
        return make_input(input_name, cb, llm_url=cfg["llm"], **stage_kw,
                          **turn.stage_kw(request.app.get("turn_model"), cfg.get("turn"), start))

    # the voice model: started, waited for, or swapped to from another qwen-stack mode, before the call begins.
    # Until "ready" the phone stays on "Connecting…"; when the model has to be started, swapped to, waited for or
    # woken, or the preset preloaded, it is told {"type": "status", "phase": "warming"} first, and says "Warming up…"
    # (an older app ignores a message type it does not know). A refusal is an "error" message, which it shows.
    starter = request.app.get("stack")
    if starter is not None:
        try:
            if await needs_warming(request.app, starter):
                await send_json({"type": "status", "phase": "warming"})
            action = await starter.ensure()
            await warm_preset(request.app, starter, action, call=True)
        except ModelUnavailable as exc:
            print(f"call refused: {exc}", flush=True)
            await send_json({"type": "error", "message": str(exc)})
            await ws.close()
            return ws
        if ws.closed:
            return ws

    try:
        session = Session(send_json, send_audio, input_factory, tts, request.app["llm"],
                          fillers=request.app["fillers"], opts=opts)
    except Exception as exc:    # e.g. the voice detector's model file is missing, or NumPy is
        await send_json({"type": "error", "message": f"the input stage could not be made: {exc}"})
        await ws.close()
        return ws
    # the visible preset (presets/voice.md), or the client's own prompt in its place for this session, and after
    # it the user's core memory block (memory.py); /preset and /healthz show the text
    session.system, remembered = memory.system_text(cfg, start)
    try:
        await session.start()
        if remembered["core"]:
            await send_json({"type": "memory", **remembered})
        if pending_audio:
            await session.feed(pending_audio)
        async for msg in ws:
            if msg.type == WSMsgType.BINARY:
                await session.feed(msg.data)
            elif msg.type == WSMsgType.TEXT:
                try:
                    await session.control(json.loads(msg.data))
                except ValueError:
                    await send_json({"type": "error", "message": "text messages must be JSON"})
            elif msg.type == WSMsgType.ERROR:
                break
    finally:
        await session.close()
    return ws


async def health(request):
    cfg = request.app["cfg"]
    return web.json_response({"ok": True, "input": cfg["input"], "tts": cfg["tts"], "llm": cfg["llm"],
                              "inputs": sorted(INPUTS), "tts_stages": sorted(TTS), "ear": cfg.get("ear"),
                              "turn": turn.describe(request.app.get("turn_model"), cfg.get("turn")),
                              "reasoning_effort": cfg["reasoning_effort"], "max_tokens": cfg["max_tokens"],
                              "speculate": cfg["session"].get("speculate"),
                              "preset": {"name": cfg.get("preset_name"), "path": cfg.get("preset_path"),
                                         "text": cfg.get("preset_text"), "warm": cfg.get("warm_result")},
                              "memory": memory.system_text(cfg)[1], "system": memory.system_text(cfg)[0],
                              "auto_model": ({"enabled": True, "last": request.app["stack"].last}
                                             if request.app.get("stack") else {"enabled": False})})


async def preset(request):
    cfg = request.app["cfg"]
    if request.query.get("format") == "json":
        return web.json_response({"name": cfg.get("preset_name"), "path": cfg.get("preset_path"),
                                  "text": cfg.get("preset_text"), "memory": memory.system_text(cfg)[1],
                                  "system": memory.system_text(cfg)[0]})
    # the whole system prompt of a call: the preset, then the user's core memory block when there is one
    return web.Response(text=(memory.system_text(cfg)[0] or "") + "\n", content_type="text/plain", charset="utf-8")


async def needs_warming(app, starter):
    """Whether this call will wait for the model: it is not up in voice mode, it is asleep, or the preset is not yet
    preloaded into this llama-server. Only a look: nothing is started or woken here. A call that comes while another
    is warming the model counts as warming too."""
    cfg = app["cfg"]
    if await starter.health() != "ready":
        return True
    pid, mode = starter.running()
    if pid is not None and mode != "voice":
        return True
    asleep = await starter.sleeping()
    if asleep:
        return True
    text = memory.system_text(cfg)[0]
    if not (text and cfg.get("warm", True)):
        return False
    return not (pid is not None and starter.warmed_pid == pid and cfg.get("warmed_text") == text)


async def warm_preset(app, starter, action, call=False):
    """Preload the voice preset into the model's prompt cache, unless it is already in this llama-server.

    For a call (call=True) the preset is preloaded again when llama-server is asleep, even if it was preloaded into
    this same llama-server before: sleeping unloads the model and with it the prompt cache, and /health still says
    ok. The preload is a request to the model, so it wakes llama-server and waits until the model is loaded again;
    "ready" is sent to the phone only after it. Calls that come together take turns here, so the model is woken
    and the preset preloaded once.
    """
    cfg = app["cfg"]
    text = memory.system_text(cfg)[0]  # the preset with the core memory block: preloaded again when either changed
    warming = bool(text and cfg.get("warm", True))
    if not warming and not (call and starter is not None):
        return
    async with app["warm_lock"]:
        pid = starter.running()[0] if starter is not None else None
        asleep = call and starter is not None and await starter.sleeping()
        if not warming:
            if asleep:
                await wake_model(app, starter)
            return
        if (starter is not None and action == "already-voice" and pid is not None and starter.warmed_pid == pid
                and cfg.get("warmed_text") == text and not asleep):
            return
        if asleep:
            print("model: llama-server is asleep; waking it and preloading the preset before the call", flush=True)
        await _warm_preset(app, starter, pid, text)


async def wake_model(app, starter):
    """Without a preset to preload: one short request, which wakes a sleeping llama-server."""
    print("model: llama-server is asleep; waking it before the call", flush=True)
    res = await app["llm"].warm("Hello.")
    if not res.get("ok"):
        print(f"model: waking llama-server failed: {res}", flush=True)


async def _warm_preset(app, starter, pid, text):
    cfg = app["cfg"]
    t0 = asyncio.get_running_loop().time()
    res = await app["llm"].warm(text)
    cfg["warmed_text"] = text if res.get("ok") else None
    res["ms"] = round((asyncio.get_running_loop().time() - t0) * 1000)
    cfg["warm_result"] = res
    if starter is not None:
        starter.warmed_pid = pid if res.get("ok") else None
    print(f"preset {cfg.get('preset_name')}: warm {res}", flush=True)


async def on_start(app):
    app["llm"] = LLM(app["cfg"]["llm"], reasoning_effort=app["cfg"]["reasoning_effort"],
                     max_tokens=app["cfg"]["max_tokens"])
    await app["llm"].start()
    app["fillers"] = load_fillers(rate=24000)
    cfg = app["cfg"]
    app["turn_model"] = turn.load(cfg.get("turn"), log=lambda line: print(line, flush=True))
    starter = None
    if cfg.get("auto_model"):
        starter = ModelStarter(cfg["llm"], launcher=cfg.get("launcher", LAUNCHER_DEFAULT),
                               timeout=cfg.get("model_timeout", 300.0), gateway_db=cfg.get("gateway_db"),
                               log=lambda line: print(line, flush=True))
        await starter.start()
    app["stack"] = starter
    # at the server's start the preset is preloaded only if the model is already up; otherwise the first call does it
    if starter is None or await starter.health() == "ready":
        await warm_preset(app, starter, "already-voice")
    elif memory.system_text(cfg)[0] and cfg.get("warm", True):
        cfg["warm_result"] = {"ok": False, "error": "the model is not up; the preset is preloaded when a call starts it"}
        print(f"preset {cfg.get('preset_name')}: warm {cfg['warm_result']}", flush=True)


async def on_stop(app):
    await app["llm"].close()
    if app.get("stack"):
        await app["stack"].close()


def build_app(cfg):
    app = web.Application()
    app["cfg"] = cfg
    app["warm_lock"] = asyncio.Lock()
    app.router.add_get("/duplex", duplex_ws)
    app.router.add_get("/healthz", health)
    app.router.add_get("/preset", preset)
    app.on_startup.append(on_start)
    app.on_cleanup.append(on_stop)
    return app


def main(argv=None):
    p = argparse.ArgumentParser(prog="python3 -m duplex", description=__doc__)
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("serve")
    s.add_argument("--host", default="127.0.0.1")
    s.add_argument("--port", type=int, default=8652)
    s.add_argument("--input", default="speechcpp", choices=sorted(INPUTS))
    s.add_argument("--tts", default="phonon", choices=sorted(TTS))
    s.add_argument("--voice", default="Harper")
    s.add_argument("--llm", default="http://127.0.0.1:8081")
    s.add_argument("--reasoning-effort", default="low")
    s.add_argument("--max-tokens", type=int, default=1500,
                   help="reply budget shared by reasoning and answer (llama.cpp counts both)")
    s.add_argument("--preset", default=DEFAULT_PRESET,
                   help="voice preset system prompt file, shown on /preset (empty string: no preset)")
    s.add_argument("--no-warm", action="store_true", help="do not preload the preset into the prompt cache")
    s.add_argument("--no-speculate", action="store_true",
                   help="do not start the model on partial transcripts while the user is talking")
    s.add_argument("--spec-stable-ms", type=int, default=300,
                   help="a partial transcript counts as stable after this long without changing")
    s.add_argument("--ear-vad", default="silero", choices=sorted(VADS),
                   help="voice detector of --input ear: silero (Silero VAD on the CPU, the file in duplex/models/) "
                        "or rms (the earlier loudness threshold)")
    s.add_argument("--ear-min-silence-ms", type=int, default=None,
                   help="--input ear: silence that ends an utterance (default: 160 with silero, 250 with rms)")
    s.add_argument("--ear-hold-ms", type=int, default=None,
                   help="--input ear: speech that begins again this long after the last speech still belongs to the "
                        "same utterance (default: 800 with silero; 0 with rms, where a stop is final)")
    s.add_argument("--ear-barge-ms", type=int, default=None,
                   help="--input ear: speech during a reply interrupts once it has gone on this long (default 1100)")
    turn.add_arguments(s)
    s.add_argument("--no-auto-model", action="store_true",
                   help="do not start the voice model when a call starts (the model must be started by hand)")
    s.add_argument("--launcher", default=LAUNCHER_DEFAULT,
                   help="the qwen-stack launcher used to start the voice model (default ~/.local/bin/qwen-stack)")
    s.add_argument("--model-timeout", type=float, default=300.0,
                   help="seconds a call waits for the voice model to start or become ready (default 300)")
    s.add_argument("--gateway-db", default=None,
                   help="the qwen-chat gateway's database, read to see whether it is writing a reply "
                        "(default ~/.local/share/qwen-chat/chat.db)")
    s.add_argument("--memory-db", default=None,
                   help="the gateway's memory database; the user's core memory block in it is put after the preset "
                        "(default ~/.local/share/qwen-chat/memory.db)")
    s.add_argument("--no-memory", action="store_true", help="do not give calls the user's core memory block")
    s.add_argument("--fillers", action="store_true", help="play a canned filler if the reply audio is late")
    s.add_argument("--filler-after-ms", type=int, default=1000,
                   help="play a filler if no answer token has come this long after the final transcript")
    h = sub.add_parser("latency", help="run the latency harness against a running server")
    h.add_argument("--url", default="ws://127.0.0.1:8652/duplex")
    h.add_argument("--clips", nargs="+", required=True)
    h.add_argument("--repeat", type=int, default=3)
    h.add_argument("--fillers", action="store_true")
    h.add_argument("--json", default=None, help="write the raw results here")
    h.add_argument("--input", default=None, choices=sorted(INPUTS))
    h.add_argument("--vad", default=None, choices=sorted(VADS), help="voice detector of the ear input for this run")
    h.add_argument("--min-silence-ms", type=int, default=None, help="ear input: silence that ends an utterance")
    h.add_argument("--hold-ms", type=int, default=None, help="ear input: how long a stopped utterance may go on")
    b = sub.add_parser("barge", help="run the barge-in and backchannel checks against a running server")
    b.add_argument("--url", default="ws://127.0.0.1:8652/duplex")
    b.add_argument("--question", required=True)
    b.add_argument("--backchannel", nargs="+", default=[])
    b.add_argument("--interrupt", nargs="+", default=[])
    b.add_argument("--input", default=None, choices=sorted(INPUTS))
    b.add_argument("--vad", default=None, choices=sorted(VADS), help="voice detector of the ear input for this run")
    b.add_argument("--json", default=None, help="write the raw results here")
    b.add_argument("--min-silence-ms", type=int, default=None, help="ear input: silence that ends an utterance")
    b.add_argument("--hold-ms", type=int, default=None, help="ear input: how long a stopped utterance may go on")
    turn.add_command(sub)
    v = sub.add_parser("vad", help="print where a voice detector hears speech in WAVE files (16 kHz mono 16-bit)")
    v.add_argument("clips", nargs="+")
    v.add_argument("--vad", default="silero", choices=sorted(VADS))
    v.add_argument("--min-silence-ms", type=int, default=None)
    v.add_argument("--hold-ms", type=int, default=None)
    args = p.parse_args(argv)

    if args.cmd == "serve":
        if args.host not in ("127.0.0.1", "::1", "localhost"):
            print("refusing to listen off loopback", file=sys.stderr)
            return 2
        cfg = {"input": args.input, "tts": args.tts, "voice": args.voice, "llm": args.llm,
               "reasoning_effort": args.reasoning_effort, "max_tokens": args.max_tokens,
               "session": {"fillers": args.fillers, "filler_after_ms": args.filler_after_ms,
                           "speculate": not args.no_speculate, "spec_stable_ms": args.spec_stable_ms,
                           "preset_name": os.path.basename(args.preset) if args.preset else None}}
        cfg["preset_path"] = os.path.abspath(args.preset) if args.preset else None
        cfg["preset_text"] = load_preset(args.preset)
        cfg["preset_name"] = os.path.basename(args.preset) if args.preset else None
        cfg["warm"] = not args.no_warm
        from .stack import GATEWAY_DB
        cfg["auto_model"] = not args.no_auto_model
        cfg["launcher"] = args.launcher
        cfg["model_timeout"] = args.model_timeout
        cfg["gateway_db"] = args.gateway_db or GATEWAY_DB
        cfg["memory_db"] = None if args.no_memory else args.memory_db or memory.MEMORY_DB
        cfg["ear"] = {"vad": args.ear_vad}
        for key, value in (("min_silence_ms", args.ear_min_silence_ms), ("hold_ms", args.ear_hold_ms),
                           ("barge_interrupt_ms", args.ear_barge_ms)):
            if value is not None:
                cfg["ear"][key] = value
        cfg["turn"] = turn.from_args(args)
        if args.input == "ear" and args.ear_vad == "silero":
            from .vad import SileroVad
            SileroVad()     # fail at the start, not at the first call, if NumPy or the model file is missing
        web.run_app(build_app(cfg), host=args.host, port=args.port, print=lambda *a: print(*a, flush=True))
        return 0
    if args.cmd == "turn":
        return turn.run(args)
    from . import harness
    if args.cmd == "latency":
        return asyncio.run(harness.latency(args))
    if args.cmd == "barge":
        return asyncio.run(harness.barge(args))
    if args.cmd == "vad":
        return harness.vad_report(args)
    return 1
