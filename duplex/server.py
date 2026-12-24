"""Duplex voice prototype: a WebSocket endpoint on 127.0.0.1:8652.

    python3 -m duplex serve [--port 8652] [--input speechcpp] [--tts phonon] [--voice Harper] [--fillers]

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

from .inputs import INPUTS, make_input
from .llm import LLM
from .session import Session
from .tts import TTS, make_tts

HERE = os.path.dirname(os.path.abspath(__file__))
FILLER_DIR = os.path.join(HERE, "fillers")
DEFAULT_PRESET = os.path.join(os.path.dirname(HERE), "presets", "voice.md")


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
        if not ws.closed:
            await ws.send_str(json.dumps(obj))

    async def send_audio(pcm):
        if not ws.closed:
            await ws.send_bytes(pcm)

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
        tts = make_tts(start.get("tts", cfg["tts"]), voice=start.get("voice", cfg["voice"]))
        if "fillers" in start:
            opts["fillers"] = bool(start["fillers"])
        input_name = start.get("input", cfg["input"])
        if input_name not in INPUTS:
            raise ValueError(f"unknown input stage {input_name!r}")
    except Exception as exc:
        await send_json({"type": "error", "message": str(exc)})
        await ws.close()
        return ws

    def input_factory(cb):
        return make_input(input_name, cb, llm_url=cfg["llm"])

    session = Session(send_json, send_audio, input_factory, tts, request.app["llm"],
                      fillers=request.app["fillers"], opts=opts)
    if isinstance(start.get("system"), str) and start["system"].strip():
        session.system = start["system"]  # the client's own prompt replaces the preset for this session
    elif cfg.get("preset_text"):
        session.system = cfg["preset_text"]  # the visible preset (presets/voice.md), shown on /preset and /healthz
    try:
        await session.start()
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
                              "inputs": sorted(INPUTS), "tts_stages": sorted(TTS),
                              "reasoning_effort": cfg["reasoning_effort"], "max_tokens": cfg["max_tokens"],
                              "speculate": cfg["session"].get("speculate"),
                              "preset": {"name": cfg.get("preset_name"), "path": cfg.get("preset_path"),
                                         "text": cfg.get("preset_text"), "warm": cfg.get("warm_result")}})


async def preset(request):
    cfg = request.app["cfg"]
    if request.query.get("format") == "json":
        return web.json_response({"name": cfg.get("preset_name"), "path": cfg.get("preset_path"),
                                  "text": cfg.get("preset_text")})
    return web.Response(text=(cfg.get("preset_text") or "") + "\n", content_type="text/plain", charset="utf-8")


async def on_start(app):
    app["llm"] = LLM(app["cfg"]["llm"], reasoning_effort=app["cfg"]["reasoning_effort"],
                     max_tokens=app["cfg"]["max_tokens"])
    await app["llm"].start()
    app["fillers"] = load_fillers(rate=24000)
    cfg = app["cfg"]
    if cfg.get("preset_text") and cfg.get("warm", True):
        # preload the preset into the model's prompt cache, whichever model --llm points at
        t0 = asyncio.get_running_loop().time()
        res = await app["llm"].warm(cfg["preset_text"])
        res["ms"] = round((asyncio.get_running_loop().time() - t0) * 1000)
        cfg["warm_result"] = res
        print(f"preset {cfg.get('preset_name')}: warm {res}", flush=True)


async def on_stop(app):
    await app["llm"].close()


def build_app(cfg):
    app = web.Application()
    app["cfg"] = cfg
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
    b = sub.add_parser("barge", help="run the barge-in and backchannel checks against a running server")
    b.add_argument("--url", default="ws://127.0.0.1:8652/duplex")
    b.add_argument("--question", required=True)
    b.add_argument("--backchannel", nargs="+", default=[])
    b.add_argument("--interrupt", nargs="+", default=[])
    b.add_argument("--input", default=None, choices=sorted(INPUTS))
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
        web.run_app(build_app(cfg), host=args.host, port=args.port, print=lambda *a: print(*a, flush=True))
        return 0
    from . import harness
    if args.cmd == "latency":
        return asyncio.run(harness.latency(args))
    if args.cmd == "barge":
        return asyncio.run(harness.barge(args))
    return 1
