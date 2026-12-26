"""The duplex server bringing the voice model up when a call starts: starting it, waiting for it, swapping another
qwen-stack mode to voice, refusing while another mode is answering, and not starting two stacks for calls that
arrive together.

Nothing real is started: the launcher is a stand-in script that records what it was asked and starts or stops a
stand-in "llama-server" (a copy of python named llama-server, so /proc shows it as qwen-stack's would), and the
reply model, the ear and the voice are stand-ins.

    python3 -m unittest tests.test_duplex_autostart -v
"""

import asyncio
import json
import logging
import os
import shutil
import sqlite3
import sys
import tempfile
import textwrap
import time
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

from aiohttp import WSMsgType, web  # noqa: E402
from aiohttp.test_utils import TestClient, TestServer  # noqa: E402

from duplex import server as duplex_server  # noqa: E402
from duplex import stack  # noqa: E402

EAR_BUILD = os.path.expanduser("~/.local/opt/qwen-llama-ear/bin/llama-server")
OTHER_BUILD = os.path.expanduser("~/.local/opt/qwen-llama/bin/llama-server")

FAKE_SERVER = r'''
import json, os, sys, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
port = int(sys.argv[sys.argv.index("--port") + 1])
state = os.environ["FAKE_STATE"]
delay = float(os.environ.get("FAKE_LOAD_SECONDS", "0"))
started = time.monotonic()
class H(BaseHTTPRequestHandler):
    def log_message(self, *a): pass
    def do_GET(self):
        if self.path == "/health":
            code, body = (200, {"status": "ok"}) if time.monotonic() - started >= delay else (503, {"status": "loading"})
        elif self.path == "/slots":
            code, body = 200, [{"id": 0, "is_processing": os.path.exists(os.path.join(state, "busy"))}]
        elif self.path == "/props":
            # as llama-server: is_sleeping, and asking does not wake it
            code, body = 200, {"is_sleeping": os.path.exists(os.path.join(state, "sleeping"))}
        else:
            code, body = 404, {}
        data = json.dumps(body).encode()
        self.send_response(code); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data))); self.end_headers(); self.wfile.write(data)
    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0); self.rfile.read(n)
        asleep = os.path.join(state, "sleeping")
        if os.path.exists(asleep):
            # as llama-server: a request wakes it, and is answered once the model is loaded again
            time.sleep(float(open(asleep).read() or 0))
            os.remove(asleep)
            with open(os.path.join(state, "wakes"), "a") as f: f.write("woke\n")
        with open(os.path.join(state, "posts"), "a") as f: f.write(self.path + "\n")
        data = json.dumps({"choices": [{"message": {"content": "x"}}], "usage": {"prompt_tokens": 7}}).encode()
        self.send_response(200); self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data))); self.end_headers(); self.wfile.write(data)
ThreadingHTTPServer(("127.0.0.1", port), H).serve_forever()
'''

FAKE_LAUNCHER = r'''#!/bin/bash
# stand-in for qwen-stack: records its arguments and starts or stops the stand-in llama-server
echo "$1" >> "$FAKE_STATE/calls"
pidfile="$FAKE_STATE/pid"
running() { [ -f "$pidfile" ] && kill -0 "$(cat "$pidfile")" 2>/dev/null; }
case "$1" in
  --stop)
    # like qwen-stack: stop the llama-server on the port, whoever started it
    for p in $(pgrep -x llama-server); do
      tr '\0' ' ' < /proc/$p/cmdline | grep -q -- "--port $FAKE_PORT " && kill $p
    done
    for i in $(seq 1 50); do curl -s "http://127.0.0.1:$FAKE_PORT/health" > /dev/null || break; sleep 0.1; done
    rm -f "$pidfile"; echo "llama-server stopped" ;;
  --voice)
    if [ -f "$FAKE_STATE/fail" ]; then echo "start check: the model does not fit in VRAM"; exit 1; fi
    if running; then echo "llama-server already listening"; exit 0; fi
    sleep "@FAKE_START_SECONDS@"
    FAKE_LOAD_SECONDS="@FAKE_LOAD_SECONDS@" setsid "$FAKE_VOICE_BIN" "$FAKE_SERVER" --port "$FAKE_PORT" --ear /x/ear.gguf \
        > "$FAKE_STATE/server.log" 2>&1 < /dev/null &
    echo $! > "$pidfile"
    for i in $(seq 1 100); do curl -sf "http://127.0.0.1:$FAKE_PORT/health" > /dev/null && break; sleep 0.1; done
    echo "llama-server is up on port $FAKE_PORT (mode: voice); not opening OpenCode" ;;
esac
'''
FAKE_LAUNCHER = FAKE_LAUNCHER.replace('"@FAKE_START_SECONDS@"', '"$' + '{FAKE_START_SECONDS:-0}"')
FAKE_LAUNCHER = FAKE_LAUNCHER.replace('"@FAKE_LOAD_SECONDS@"', '"$' + '{FAKE_LOAD_SECONDS:-0}"')


def free_port():
    import socket
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class Base(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.mkdtemp(prefix="duplex-autostart-")
        self.state = os.path.join(self.tmp, "state")
        os.makedirs(self.state)
        self.port = free_port()
        self.voice_bin = os.path.join(self.tmp, "llama-server")
        shutil.copy(os.path.realpath(sys.executable), self.voice_bin)
        self.server_py = os.path.join(self.tmp, "fake_server.py")
        Path(self.server_py).write_text(FAKE_SERVER)
        self.launcher = os.path.join(self.tmp, "qwen-stack")
        Path(self.launcher).write_text(FAKE_LAUNCHER)
        os.chmod(self.launcher, 0o755)
        self.db = os.path.join(self.tmp, "chat.db")
        db = sqlite3.connect(self.db)
        db.execute("CREATE TABLE messages (id INTEGER PRIMARY KEY, status TEXT NOT NULL DEFAULT 'done')")
        db.commit()
        db.close()
        self.env = {"FAKE_STATE": self.state, "FAKE_PORT": str(self.port), "FAKE_VOICE_BIN": self.voice_bin,
                    "FAKE_SERVER": self.server_py}
        self.old_env = {k: os.environ.get(k) for k in self.env}
        os.environ.update(self.env)
        self.procs = []
        self.clients = []

    async def asyncTearDown(self):
        for c in self.clients:
            await c.close()
        for p in self.procs:
            if p.returncode is None:
                p.kill()
                await p.wait()
        for pid, _ in stack.servers_on_port(self.port):
            try:
                os.kill(pid, 9)
            except OSError:
                pass
        for k, v in self.old_env.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
        shutil.rmtree(self.tmp, ignore_errors=True)

    def calls(self):
        p = os.path.join(self.state, "calls")
        return Path(p).read_text().split() if os.path.exists(p) else []

    async def start_model(self, voice=True, load_seconds=0):
        """A stand-in llama-server on the port, as voice mode or as another mode (another build, no --ear)."""
        args = [self.voice_bin, self.server_py, "--port", str(self.port), "-c", "73728"]
        if voice:
            args += ["--ear", "/x/ear.gguf"]
        else:
            args[0] = OTHER_BUILD        # argv[0] as another mode's build would show it
        env = dict(os.environ, FAKE_LOAD_SECONDS=str(load_seconds))
        p = await asyncio.create_subprocess_exec(*args, env=env, executable=self.voice_bin,
                                                 stdout=asyncio.subprocess.DEVNULL, stderr=asyncio.subprocess.DEVNULL)
        self.procs.append(p)
        for _ in range(100):
            if stack.servers_on_port(self.port):
                break
            await asyncio.sleep(0.05)
        await asyncio.sleep(0.2)
        return p

    def starter(self, **kw):
        kw.setdefault("launcher", self.launcher)
        kw.setdefault("timeout", 20)
        kw.setdefault("poll", 0.1)
        kw.setdefault("gateway_db", self.db)
        kw.setdefault("use_scope", False)
        kw.setdefault("log", lambda line: None)
        return stack.ModelStarter(f"http://127.0.0.1:{self.port}", **kw)


class ModeTest(unittest.TestCase):
    def test_voice_is_the_ear_build_with_ear(self):
        self.assertEqual(stack.mode_of([EAR_BUILD, "-c", "73728", "--ear", "/x", "--port", "8081"]), "voice")

    def test_everyday_has_the_same_context_but_is_another_mode(self):
        self.assertEqual(stack.mode_of([OTHER_BUILD, "-c", "73728", "--port", "8081"]), "other")

    def test_the_ear_build_without_ear_is_not_voice(self):
        self.assertEqual(stack.mode_of([EAR_BUILD, "-c", "73728", "--port", "8081"]), "other")

    def test_voice_behind_bwrap_is_voice(self):
        self.assertEqual(stack.mode_of(["bwrap", "--dev-bind", "/", "/", EAR_BUILD, "--ear", "/x"]), "voice")

    def test_the_default_mode_is_another_mode(self):
        self.assertEqual(stack.mode_of(["llama-server", "-c", "131072", "--n-cpu-moe", "10"]), "other")


class StarterTest(Base):
    async def test_model_down_starts_voice(self):
        s = self.starter()
        await s.start()
        try:
            self.assertEqual(await s.ensure(), "started-voice")
            self.assertEqual(self.calls(), ["--voice"])
            self.assertEqual(s.running()[1], "voice")
            self.assertEqual(await s.health(), "ready")
        finally:
            await s.close()

    async def test_already_voice_starts_nothing(self):
        await self.start_model(voice=True)
        s = self.starter()
        await s.start()
        try:
            self.assertEqual(await s.ensure(), "already-voice")
            self.assertEqual(self.calls(), [])
        finally:
            await s.close()

    async def test_voice_still_loading_is_waited_for_not_started_again(self):
        await self.start_model(voice=True, load_seconds=1.0)
        s = self.starter()
        await s.start()
        try:
            self.assertEqual(await s.ensure(), "waited-for-voice")
            self.assertEqual(self.calls(), [])
        finally:
            await s.close()

    async def test_another_mode_that_is_idle_is_swapped_to_voice(self):
        other = await self.start_model(voice=False)
        s = self.starter()
        await s.start()
        try:
            self.assertEqual(s.running()[1], "other")
            self.assertEqual(await s.ensure(), "swapped-to-voice")
            self.assertEqual(self.calls(), ["--stop", "--voice"])
            await asyncio.wait_for(other.wait(), 5)
            self.assertEqual(s.running()[1], "voice")
        finally:
            await s.close()

    async def test_another_mode_answering_is_not_stopped(self):
        other = await self.start_model(voice=False)
        Path(os.path.join(self.state, "busy")).write_text("")
        s = self.starter()
        await s.start()
        try:
            with self.assertRaises(stack.ModelUnavailable) as cm:
                await s.ensure()
            self.assertEqual(str(cm.exception), stack.BUSY_MESSAGE)
            self.assertIn("busy answering in another mode", str(cm.exception))
            self.assertEqual(self.calls(), [])
            self.assertIsNone(other.returncode)
        finally:
            await s.close()

    async def test_another_mode_is_not_stopped_when_it_becomes_busy_before_the_stop(self):
        other = await self.start_model(voice=False)
        s = self.starter()
        await s.start()
        checks = []

        async def busy():
            checks.append(1)
            return None if len(checks) == 1 else "became busy"

        s.busy = busy
        try:
            with self.assertRaises(stack.ModelUnavailable) as cm:
                await s.ensure()
            self.assertEqual(str(cm.exception), stack.BUSY_MESSAGE)
            self.assertEqual(len(checks), 2)
            self.assertEqual(self.calls(), [])
            self.assertIsNone(other.returncode)
        finally:
            await s.close()

    async def test_a_reply_the_gateway_is_writing_counts_as_busy(self):
        other = await self.start_model(voice=False)
        db = sqlite3.connect(self.db)
        db.execute("INSERT INTO messages (status) VALUES ('generating')")
        db.commit()
        db.close()
        s = self.starter()
        await s.start()
        try:
            with self.assertRaises(stack.ModelUnavailable):
                await s.ensure()
            self.assertEqual(self.calls(), [])
            self.assertIsNone(other.returncode)
        finally:
            await s.close()

    async def test_a_program_holding_a_connection_to_the_model_counts_as_busy(self):
        other = await self.start_model(voice=False)
        s = self.starter()
        await s.start()
        holder = None
        try:
            for _ in range(100):
                if await s.health() == "ready":
                    break
                await asyncio.sleep(0.05)
            holder = await asyncio.create_subprocess_exec(sys.executable, "-c", textwrap.dedent(f"""
                import socket, time
                c = socket.create_connection(("127.0.0.1", {self.port}))
                time.sleep(30)"""))
            self.procs.append(holder)
            for _ in range(100):
                if s.others_connected():
                    break
                await asyncio.sleep(0.05)
            self.assertTrue(s.others_connected())
            with self.assertRaises(stack.ModelUnavailable):
                await s.ensure()
            self.assertEqual(self.calls(), [])
            self.assertIsNone(other.returncode)
        finally:
            await s.close()

    async def test_calls_that_arrive_together_start_one_stack(self):
        os.environ["FAKE_START_SECONDS"] = "1"
        s = self.starter()
        await s.start()
        try:
            results = await asyncio.gather(s.ensure(), s.ensure(), s.ensure())
            self.assertEqual(results, ["started-voice"] * 3)
            self.assertEqual(self.calls(), ["--voice"])
        finally:
            os.environ.pop("FAKE_START_SECONDS", None)
            await s.close()

    async def test_a_start_that_fails_is_reported(self):
        Path(os.path.join(self.state, "fail")).write_text("")
        s = self.starter()
        await s.start()
        try:
            with self.assertRaises(stack.ModelUnavailable) as cm:
                await s.ensure()
            self.assertIn("could not be started", str(cm.exception))
            self.assertIn("VRAM", str(cm.exception))
        finally:
            await s.close()

    async def test_a_model_that_never_gets_ready_times_out(self):
        await self.start_model(voice=True, load_seconds=60)
        s = self.starter(timeout=1.0)
        await s.start()
        try:
            with self.assertRaises(stack.ModelUnavailable) as cm:
                await s.ensure()
            self.assertIn("within 1 seconds", str(cm.exception))
        finally:
            await s.close()

    async def test_something_else_on_the_port_is_left_alone(self):
        async def ok(r):
            return web.json_response({"status": "ok"})
        app = web.Application()
        app.router.add_get("/health", ok)
        runner = web.AppRunner(app)
        await runner.setup()
        await web.TCPSite(runner, "127.0.0.1", self.port).start()
        s = self.starter()
        await s.start()
        try:
            with self.assertRaises(stack.ModelUnavailable) as cm:
                await s.ensure()
            self.assertIn("other than qwen-stack", str(cm.exception))
            self.assertEqual(self.calls(), [])
        finally:
            await s.close()
            await runner.cleanup()

    def test_the_launcher_runs_in_a_scope_of_its_own(self):
        s = self.starter(use_scope=True)
        cmd = s.command("--voice")
        if shutil.which("systemd-run"):
            self.assertEqual(cmd[:4], ["systemd-run", "--user", "--scope", "--quiet"])
            self.assertTrue(cmd[4].startswith("--unit=duplex-voice-model-"))
        self.assertEqual(cmd[-2:], [self.launcher, "--voice"])


class CallTest(Base):
    """The WebSocket call: {"type": "start"} in, "ready" out once the model is up and the preset preloaded."""

    async def duplex(self):
        preset = os.path.join(self.tmp, "voice.md")
        Path(preset).write_text("Speak briefly.")
        cfg = {"input": "ear", "tts": "phonon", "voice": "Harper", "llm": f"http://127.0.0.1:{self.port}",
               "reasoning_effort": "low", "max_tokens": 100, "session": {"fillers": False, "preset_name": "voice.md"},
               "preset_path": preset, "preset_text": "Speak briefly.", "preset_name": "voice.md", "warm": True,
               "ear": {"vad": "rms"}, "auto_model": True, "launcher": self.launcher, "model_timeout": 20,
               "gateway_db": self.db}
        app = duplex_server.build_app(cfg)
        client = TestClient(TestServer(app))
        await client.start_server()
        self.clients.append(client)
        # the stand-in launcher must not use a scope here
        app["stack"].use_scope = False
        app["stack"].poll = 0.1
        return client, cfg

    async def call(self, client):
        ws = await client.ws_connect("/duplex")
        await ws.send_str(json.dumps({"type": "start"}))
        msg = await asyncio.wait_for(ws.receive(), 30)
        return ws, msg

    def posts(self):
        p = os.path.join(self.state, "posts")
        return Path(p).read_text().count("\n") if os.path.exists(p) else 0

    async def test_a_call_with_the_model_down_starts_it_and_gets_ready(self):
        client, cfg = await self.duplex()
        ws, msg = await self.call(client)
        self.assertEqual(msg.type, WSMsgType.TEXT, msg)
        first = json.loads(msg.data)
        self.assertEqual(first, {"type": "status", "phase": "warming"}, first)   # the model has to be started
        msg = await asyncio.wait_for(ws.receive(), 30)
        first = json.loads(msg.data)
        self.assertEqual(first["type"], "ready", first)
        self.assertEqual(self.calls(), ["--voice"])
        self.assertTrue(cfg["warm_result"]["ok"], cfg["warm_result"])
        self.assertGreaterEqual(self.posts(), 1)
        health = await (await client.get("/healthz")).json()
        self.assertEqual(health["auto_model"]["last"]["action"], "started-voice")
        await ws.close()
        # a second call finds voice mode up and does not start or preload again
        posts = self.posts()
        ws, msg = await self.call(client)
        self.assertEqual(json.loads(msg.data)["type"], "ready")
        self.assertEqual(self.calls(), ["--voice"])
        self.assertEqual(self.posts(), posts)
        await ws.close()

    async def test_a_call_while_another_mode_answers_is_refused_with_an_error(self):
        other = await self.start_model(voice=False)
        Path(os.path.join(self.state, "busy")).write_text("")
        client, cfg = await self.duplex()
        ws, msg = await self.call(client)
        reply = json.loads(msg.data)
        self.assertEqual(reply, {"type": "status", "phase": "warming"})   # another mode is running: it may be swapped
        reply = json.loads((await asyncio.wait_for(ws.receive(), 30)).data)
        self.assertEqual(reply, {"type": "error", "message": stack.BUSY_MESSAGE})
        self.assertEqual(self.calls(), [])
        self.assertIsNone(other.returncode)
        await ws.close()

    async def test_a_call_swaps_an_idle_other_mode_and_gets_ready(self):
        await self.start_model(voice=False)
        client, cfg = await self.duplex()
        ws, msg = await self.call(client)
        self.assertEqual(json.loads(msg.data), {"type": "status", "phase": "warming"}, msg)
        msg = await asyncio.wait_for(ws.receive(), 30)
        self.assertEqual(json.loads(msg.data)["type"], "ready", msg)
        self.assertEqual(self.calls(), ["--stop", "--voice"])
        self.assertTrue(cfg["warm_result"]["ok"])
        await ws.close()



class VoiceAndWakeTest(CallTest):
    """The voice named in {"type": "start"}, and waking a sleeping llama-server before "ready"."""

    async def call_with(self, client, start):
        ws = await client.ws_connect("/duplex")
        await ws.send_str(json.dumps(start))
        msg = await asyncio.wait_for(ws.receive(), 30)
        return ws, msg

    def wakes(self):
        p = os.path.join(self.state, "wakes")
        return Path(p).read_text().count("\n") if os.path.exists(p) else 0

    async def test_the_voice_in_start_is_the_voice_of_the_call(self):
        await self.start_model()
        client, cfg = await self.duplex()
        for wanted, spoken in (("Tilly", "Tilly"), ("Zoey", "Zoey"), ("NoSuchVoice", "Harper"), ("", "Harper"),
                               (7, "Harper"), (None, "Harper")):
            ws, msg = await self.call_with(client, {"type": "start", "voice": wanted})
            ready = json.loads(msg.data)
            self.assertEqual(ready["type"], "ready", ready)
            self.assertEqual(ready["voice"], spoken, (wanted, ready))
            await ws.close()
        # no voice in start: the server's own
        ws, msg = await self.call(client)
        self.assertEqual(json.loads(msg.data)["voice"], "Harper")
        await ws.close()

    async def test_a_sleeping_model_is_woken_and_the_preset_preloaded_before_ready(self):
        await self.start_model()
        client, cfg = await self.duplex()          # warms the preset at its start
        ws, msg = await self.call(client)          # awake and warmed: no preload again
        self.assertEqual(json.loads(msg.data)["type"], "ready")
        await ws.close()
        posts = self.posts()
        Path(os.path.join(self.state, "sleeping")).write_text("1.5")   # waking takes 1.5 s
        t0 = time.monotonic()
        ws = await client.ws_connect("/duplex")
        await ws.send_str(json.dumps({"type": "start"}))
        # while it wakes, the phone is told, so that it says "Warming up..." and not "Connecting..."
        msg = await asyncio.wait_for(ws.receive(), 0.7)
        self.assertEqual(json.loads(msg.data), {"type": "status", "phase": "warming"}, msg)
        msg = await asyncio.wait_for(ws.receive(), 30)
        took = time.monotonic() - t0
        self.assertEqual(json.loads(msg.data)["type"], "ready", msg)
        self.assertGreaterEqual(took, 1.5)
        self.assertEqual(self.wakes(), 1)
        self.assertEqual(self.posts(), posts + 1)
        self.assertFalse(os.path.exists(os.path.join(self.state, "sleeping")))
        self.assertTrue(cfg["warm_result"]["ok"])
        self.assertEqual(self.calls(), [])
        await ws.close()
        # awake again: the next call does not preload again
        posts = self.posts()
        ws, msg = await self.call(client)
        self.assertEqual(json.loads(msg.data)["type"], "ready")
        self.assertEqual(self.posts(), posts)
        await ws.close()

    async def test_a_changed_core_memory_block_is_preloaded_before_the_next_call(self):
        from qwenchat import memory as user_memory
        store = user_memory.MemoryStore(os.path.join(self.tmp, "gateway"))
        try:
            await self.start_model()
            client, cfg = await self.duplex()          # warms the preset at its start
            cfg["memory_db"] = str(store.path)         # an empty block: the calls are as without memory
            ws, msg = await self.call(client)
            self.assertEqual(json.loads(msg.data)["type"], "ready")
            await ws.close()
            posts = self.posts()
            core = store.set_core("Is vegetarian.")    # the user writes the block in the app
            ws, msg = await self.call(client)
            self.assertEqual(json.loads(msg.data), {"type": "status", "phase": "warming"}, msg)
            msg = await asyncio.wait_for(ws.receive(), 30)
            self.assertEqual(json.loads(msg.data)["type"], "ready", msg)
            self.assertEqual(self.posts(), posts + 1, "the preset with the block is preloaded once")
            msg = await asyncio.wait_for(ws.receive(), 30)   # the phone is told that the call has the block
            self.assertEqual(json.loads(msg.data), {"type": "memory", "core": True, "rev": core["rev"]})
            await ws.close()
            text = await (await client.get("/preset")).text()
            self.assertEqual(text, "Speak briefly.\n\n" + user_memory.CORE_HEAD + "Is vegetarian.\n")
            # unchanged: the next call is ready at once
            ws, msg = await self.call(client)
            self.assertEqual(json.loads(msg.data)["type"], "ready")
            self.assertEqual(self.posts(), posts + 1)
            await ws.close()
        finally:
            store.db.close()

    async def test_calls_that_arrive_together_wake_the_model_once(self):
        await self.start_model()
        client, cfg = await self.duplex()
        ws, msg = await self.call(client)
        await ws.close()
        posts = self.posts()
        Path(os.path.join(self.state, "sleeping")).write_text("1.0")
        results = await asyncio.gather(self.call(client), self.call(client))
        for ws, msg in results:
            self.assertEqual(json.loads(msg.data), {"type": "status", "phase": "warming"}, msg)
            msg = await asyncio.wait_for(ws.receive(), 30)
            self.assertEqual(json.loads(msg.data)["type"], "ready", msg)
            await ws.close()
        self.assertEqual(self.wakes(), 1)
        self.assertEqual(self.posts(), posts + 1)

    async def test_a_warm_call_is_ready_at_once_without_warming(self):
        await self.start_model()
        client, cfg = await self.duplex()          # warms the preset at its start
        for _ in range(2):
            ws, msg = await self.call(client)      # awake and warmed: "ready" is the first message
            self.assertEqual(json.loads(msg.data)["type"], "ready", msg)
            await ws.close()
        self.assertEqual(self.wakes(), 0)

    async def test_a_cold_start_says_warming_before_ready(self):
        os.environ["FAKE_START_SECONDS"] = "1.5"
        try:
            client, cfg = await self.duplex()
            ws = await client.ws_connect("/duplex")
            await ws.send_str(json.dumps({"type": "start"}))
            msg = await asyncio.wait_for(ws.receive(), 1.0)
            self.assertEqual(json.loads(msg.data), {"type": "status", "phase": "warming"}, msg)
            msg = await asyncio.wait_for(ws.receive(), 30)
            self.assertEqual(json.loads(msg.data)["type"], "ready", msg)
            self.assertEqual(self.calls(), ["--voice"])
            await ws.close()
        finally:
            os.environ.pop("FAKE_START_SECONDS", None)

    async def test_hanging_up_while_the_model_wakes_ends_quietly(self):
        await self.start_model()
        client, cfg = await self.duplex()
        ws, msg = await self.call(client)
        await ws.close()
        Path(os.path.join(self.state, "sleeping")).write_text("1.5")
        self.server_errors = []
        loop = asyncio.get_running_loop()
        old_handler = loop.get_exception_handler()
        loop.set_exception_handler(lambda lp, ctx: self.server_errors.append(str(ctx.get("exception") or ctx["message"])))
        self.addCleanup(loop.set_exception_handler, old_handler)
        with self.assertLogs(level="ERROR") as logs:
            logging.getLogger("test").error("no error from the server")   # assertLogs wants at least one record
            ws = await client.ws_connect("/duplex")
            await ws.send_str(json.dumps({"type": "start"}))
            msg = await asyncio.wait_for(ws.receive(), 1.0)
            self.assertEqual(json.loads(msg.data), {"type": "status", "phase": "warming"}, msg)
            await ws.close()                       # the phone hangs up while the model is waking
            for _ in range(100):
                if self.wakes() == 1:
                    break
                await asyncio.sleep(0.05)
            await asyncio.sleep(0.5)               # "ready" would be sent now
        self.assertEqual(self.wakes(), 1)
        self.server_errors += [line for line in logs.output if "no error from the server" not in line]
        self.assertEqual(self.server_errors, [], self.server_errors)
        # the server is fine: the next call gets "ready"
        ws, msg = await self.call(client)
        self.assertEqual(json.loads(msg.data)["type"], "ready", msg)
        await ws.close()
