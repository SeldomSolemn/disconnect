"""Brings the voice model up when a call starts.

The duplex server talks to llama-server on 127.0.0.1:8081, which "qwen-stack --voice" starts. Until now a call
failed when nothing was listening there. Now, when a call starts:

    nothing on the port          "qwen-stack --voice" is run, and the call waits until the model is healthy
    voice mode, still loading    the call waits until it is healthy
    voice mode, healthy          nothing to do
    another qwen-stack mode      it is stopped with "qwen-stack --stop" and "qwen-stack --voice" is started,
                                 unless it is answering a request right now; then the call is refused
    something else on the port   the call is refused; nothing is stopped

Calls that arrive while this is under way wait for the same run, so two stacks are never started. The launcher
runs in a transient systemd user scope of its own, outside the duplex service's cgroup, so restarting or stopping
duplex does not kill llama-server. The model is never stopped after a call.

The mode is read from the command line of the llama-server on the port, the way qwen-stack tells its modes apart:
voice runs the ear build (~/.local/opt/qwen-llama-ear) with --ear; everyday has the same context size (73728) but
runs the other build without --ear.

Whether another mode is busy: llama-server's /slots (is_processing), the established connections other programs
hold to the port (a reply that is being streamed, also one from a program that is between tokens), and the
qwen-chat gateway's database, where a reply being written has status 'generating' (covers a reply that is running
a tool between two requests to the model). /api/status of the gateway needs a sign-in, so it is not asked.
"""

import asyncio
import os
import shutil
import sqlite3
import time
from urllib.parse import urlsplit

import aiohttp

LAUNCHER = os.path.expanduser("~/.local/bin/qwen-stack")
EAR_BUILD = os.path.expanduser("~/.local/opt/qwen-llama-ear")
GATEWAY_DB = os.path.expanduser("~/.local/share/qwen-chat/chat.db")
SCOPE_UNIT = "duplex-voice-model"

BUSY_MESSAGE = "The model is busy answering in another mode. Try the call again when that answer is finished."


class ModelUnavailable(Exception):
    """The call cannot start. The message is meant for the caller."""


def _read(path, mode="r"):
    try:
        with open(path, mode) as f:
            return f.read()
    except OSError:
        return None


def servers_on_port(port, proc="/proc"):
    """[(pid, argv)] of the llama-server processes started with --port <port>, zombies left out."""
    found = []
    try:
        names = os.listdir(proc)
    except OSError:
        return found
    for name in names:
        if not name.isdigit():
            continue
        base = os.path.join(proc, name)
        comm = _read(os.path.join(base, "comm"))
        if comm is None or comm.strip() != "llama-server":
            continue
        stat = _read(os.path.join(base, "stat")) or ""
        # the state is the first field after the ")" that ends the command name
        state = stat[stat.rfind(")") + 2:stat.rfind(")") + 3]
        if state in ("Z", "X"):
            continue
        raw = _read(os.path.join(base, "cmdline"), "rb")
        if not raw:
            continue
        argv = [a.decode("utf-8", "replace") for a in raw.split(b"\0") if a]
        if any(argv[i] == "--port" and argv[i + 1] == str(port) for i in range(len(argv) - 1)):
            found.append((int(name), argv))
    return sorted(found)


def mode_of(argv):
    """"voice" if this llama-server command line is qwen-stack's voice mode, otherwise "other"."""
    # --ear is only on the voice mode's command line; the build it runs from may be reached through bwrap, so the
    # program name is not relied on
    return "voice" if "--ear" in argv else "other"


def _hex_port(port):
    return f"{port:04X}"


def established_peers(port, proc="/proc"):
    """Socket inodes of the clients with an established connection to 127.0.0.1:<port> (or [::1])."""
    server_inodes, client_inodes = set(), set()
    want = _hex_port(port)
    for table in ("net/tcp", "net/tcp6"):
        text = _read(os.path.join(proc, table))
        if not text:
            continue
        for line in text.splitlines()[1:]:
            parts = line.split()
            if len(parts) < 10 or parts[3] != "01":       # 01: ESTABLISHED
                continue
            local_port = parts[1].rsplit(":", 1)[-1].upper()
            remote_port = parts[2].rsplit(":", 1)[-1].upper()
            if local_port == want:
                server_inodes.add(parts[9])
            elif remote_port == want:
                client_inodes.add(parts[9])
    return client_inodes


def socket_owners(inodes, proc="/proc"):
    """{inode: [pid]} for the given socket inodes."""
    owners = {i: [] for i in inodes}
    if not inodes:
        return owners
    for name in os.listdir(proc):
        if not name.isdigit():
            continue
        fd_dir = os.path.join(proc, name, "fd")
        try:
            fds = os.listdir(fd_dir)
        except OSError:
            continue
        for fd in fds:
            try:
                target = os.readlink(os.path.join(fd_dir, fd))
            except OSError:
                continue
            if target.startswith("socket:[") and target[8:-1] in owners:
                owners[target[8:-1]].append(int(name))
    return owners


def gateway_running(proc="/proc"):
    """Whether a qwen-chat gateway process is running."""
    for name in os.listdir(proc):
        if not name.isdigit():
            continue
        raw = _read(os.path.join(proc, name, "cmdline"), "rb") or b""
        args = raw.split(b"\0")
        if b"serve" in args and any(a.endswith(b"qwenchat") or a.endswith(b"qwen-chat") or a == b"qwenchat"
                                    for a in args[:-1]):
            return True
    return False


def gateway_generating(db_path=GATEWAY_DB):
    """How many replies the qwen-chat gateway is writing, from its database (read only). 0 if it cannot be read,
    or if no gateway runs: a reply left 'generating' by a gateway that died is not being written."""
    if not db_path or not os.path.exists(db_path) or not gateway_running():
        return 0
    try:
        db = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True, timeout=1.0)
        try:
            return int(db.execute("SELECT COUNT(*) FROM messages WHERE status='generating'").fetchone()[0])
        finally:
            db.close()
    except sqlite3.Error:
        return 0


class ModelStarter:
    def __init__(self, llm_url="http://127.0.0.1:8081", launcher=LAUNCHER, timeout=300.0, poll=1.0,
                 gateway_db=GATEWAY_DB, use_scope=True, log=print):
        parts = urlsplit(llm_url)
        self.url = llm_url.rstrip("/")
        self.host = parts.hostname or "127.0.0.1"
        self.port = parts.port or 80
        self.launcher = launcher
        self.timeout = timeout
        self.poll = poll
        self.gateway_db = gateway_db
        self.use_scope = use_scope
        self.log = log
        self.lock = asyncio.Lock()
        self.task = None
        self.http = None
        self.warmed_pid = None       # the llama-server the preset was last preloaded into
        self.last = None             # a short report of the last run, for /healthz

    async def start(self):
        self.http = aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=5))

    async def close(self):
        if self.http:
            await self.http.close()

    # ---- what is running ------------------------------------------------------------------------

    async def health(self):
        """"ready", "loading" (listening, not ready yet) or "down"."""
        try:
            async with self.http.get(f"{self.url}/health") as r:
                return "ready" if r.status == 200 else "loading"
        except (aiohttp.ClientError, asyncio.TimeoutError, OSError):
            try:
                _, writer = await asyncio.wait_for(asyncio.open_connection(self.host, self.port), 2)
                writer.close()
                return "loading"
            except (OSError, asyncio.TimeoutError):
                return "down"

    def running(self):
        """(pid, mode) of the llama-server on the port, or (None, None)."""
        found = servers_on_port(self.port)
        if not found:
            return None, None
        pid, argv = found[0]
        return pid, mode_of(argv)

    async def sleeping(self):
        """Whether llama-server is asleep (--sleep-idle-seconds): it has unloaded the model, but /health still says ok.

        /props says so in "is_sleeping" and can be asked while it sleeps without waking it. False when it does
        not say, or cannot be asked.
        """
        try:
            async with self.http.get(f"{self.url}/props") as r:
                if r.status != 200:
                    return False
                props = await r.json(content_type=None)
        except (aiohttp.ClientError, asyncio.TimeoutError, OSError, ValueError):
            return False
        return isinstance(props, dict) and props.get("is_sleeping") is True

    async def slots_busy(self):
        try:
            async with self.http.get(f"{self.url}/slots") as r:
                if r.status != 200:
                    return False
                slots = await r.json(content_type=None)
        except (aiohttp.ClientError, asyncio.TimeoutError, OSError, ValueError):
            return False
        return isinstance(slots, list) and any(isinstance(s, dict) and s.get("is_processing") for s in slots)

    def others_connected(self):
        """Programs other than this one and the llama-server itself that hold a connection to the port."""
        owners = socket_owners(established_peers(self.port), "/proc")
        mine = {os.getpid()} | {pid for pid, _ in servers_on_port(self.port)}
        return sorted({pid for pids in owners.values() for pid in pids} - mine)

    async def busy(self):
        """Why the model on the port is busy answering right now, or None."""
        if await self.slots_busy():
            return "llama-server is processing a request (/slots)"
        peers = await asyncio.to_thread(self.others_connected)
        if peers:
            names = []
            for pid in peers:
                names.append((_read(f"/proc/{pid}/comm") or "?").strip() + f" ({pid})")
            return "a connection to the model is open from " + ", ".join(names)
        n = await asyncio.to_thread(gateway_generating, self.gateway_db)
        if n:
            return f"the chat gateway is writing {n} reply(s)"
        return None

    # ---- running qwen-stack ---------------------------------------------------------------------

    def command(self, action):
        cmd = [self.launcher, action]
        if self.use_scope and shutil.which("systemd-run"):
            # a scope of its own: llama-server is not in duplex.service's cgroup and outlives it.
            # No --collect: that is for units, and a scope that fails stays only until it is reset.
            unit = f"{SCOPE_UNIT}-{os.getpid()}-{time.monotonic_ns()}"
            cmd = ["systemd-run", "--user", "--scope", "--quiet", f"--unit={unit}"] + cmd
        return cmd

    async def run_launcher(self, action, deadline):
        env = dict(os.environ, QWEN_STACK_NO_UI="1")
        cmd = self.command(action)
        self.log(f"model: running {' '.join(cmd)}")
        proc = await asyncio.create_subprocess_exec(*cmd, stdin=asyncio.subprocess.DEVNULL,
                                                    stdout=asyncio.subprocess.PIPE,
                                                    stderr=asyncio.subprocess.STDOUT, env=env,
                                                    start_new_session=True)
        left = max(1.0, deadline - time.monotonic())
        try:
            out, _ = await asyncio.wait_for(proc.communicate(), left)
        except asyncio.TimeoutError:
            proc.kill()
            await proc.wait()
            raise ModelUnavailable(f"The voice model did not start within {int(self.timeout)} seconds "
                                   f"(qwen-stack {action} timed out).")
        text = out.decode("utf-8", "replace").strip()
        for line in text.splitlines():
            self.log(f"model: qwen-stack {action}: {line}")
        return proc.returncode, text

    @staticmethod
    def _tail(text, n=3):
        lines = [line.strip() for line in text.splitlines() if line.strip()]
        return " / ".join(lines[-n:])[:300]

    async def wait_healthy(self, deadline):
        while True:
            if await self.health() == "ready":
                return
            if time.monotonic() > deadline:
                raise ModelUnavailable(f"The voice model did not become ready within {int(self.timeout)} seconds.")
            await asyncio.sleep(self.poll)

    # ---- the check a call makes -----------------------------------------------------------------

    async def ensure(self):
        """Returns when the voice model is healthy. Raises ModelUnavailable with a message for the caller."""
        async with self.lock:
            if self.task is None or self.task.done():
                self.task = asyncio.create_task(self._ensure())
            task = self.task
        # a caller that hangs up does not cancel the start for the others, or leave the model half started
        return await asyncio.shield(task)

    async def _ensure(self):
        t0 = time.monotonic()
        deadline = t0 + self.timeout
        report = {"at": time.strftime("%Y-%m-%d %H:%M:%S")}
        try:
            action = await self._prepare(deadline, report)
            report["action"] = action
            return action
        except ModelUnavailable as exc:
            report["error"] = str(exc)
            raise
        finally:
            report["seconds"] = round(time.monotonic() - t0, 1)
            self.last = report

    async def _prepare(self, deadline, report):
        health = await self.health()
        pid, mode = self.running()
        report["before"] = {"health": health, "pid": pid, "mode": mode}

        if health != "down" and pid is None:
            if health == "ready" and mode is None:
                # something answers on the port, but it is not a llama-server we can see
                raise ModelUnavailable("Something other than qwen-stack's llama-server is answering on the model "
                                       "port, so the voice model was not started.")
        if pid is not None and mode == "voice":
            if health == "ready":
                return "already-voice"
            await self.wait_healthy(deadline)
            return "waited-for-voice"
        if health == "down" and pid is None:
            code, text = await self.run_launcher("--voice", deadline)
            if code != 0:
                # someone may have started it meanwhile; then it is fine if it is voice
                _, now_mode = self.running()
                if not (now_mode == "voice" and await self.health() == "ready"):
                    raise ModelUnavailable("The voice model could not be started: " + (self._tail(text) or
                                                                                     f"qwen-stack exited with {code}"))
            await self.wait_healthy(deadline)
            return "started-voice"
        if pid is None:
            raise ModelUnavailable("Something other than qwen-stack's llama-server is using the model port, so the "
                                   "voice model was not started.")

        # another mode is running (or loading): swap it for voice unless it is answering right now
        why = await self.busy()
        if why:
            self.log(f"model: not swapping from {mode} mode (pid {pid}): {why}")
            raise ModelUnavailable(BUSY_MESSAGE)
        await asyncio.sleep(0.2)
        now_pid, now_mode = self.running()
        if now_pid == pid:
            why = await self.busy()          # again, right before the stop
            if why:
                self.log(f"model: not swapping from {mode} mode (pid {pid}): {why}")
                raise ModelUnavailable(BUSY_MESSAGE)
        elif now_pid is not None and now_mode == "voice":
            await self.wait_healthy(deadline)
            return "waited-for-voice"
        if now_pid == pid:
            self.log(f"model: swapping pid {pid} ({mode} mode) to voice mode")
            code, text = await self.run_launcher("--stop", deadline)
            if code != 0:
                raise ModelUnavailable("The model running in another mode could not be stopped: " +
                                       (self._tail(text) or f"qwen-stack --stop exited with {code}"))
            for _ in range(100):
                if not self.running() and await self.health() == "down":
                    break
                await asyncio.sleep(0.2)
        code, text = await self.run_launcher("--voice", deadline)
        if code != 0:
            _, now_mode = self.running()
            if not (now_mode == "voice" and await self.health() == "ready"):
                raise ModelUnavailable("The voice model could not be started: " + (self._tail(text) or
                                                                                 f"qwen-stack exited with {code}"))
        await self.wait_healthy(deadline)
        return "swapped-to-voice"

