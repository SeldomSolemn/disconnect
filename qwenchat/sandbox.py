"""Running code the model wrote, in a box.

Off unless "code" is set in the config, and then only in chats where it was turned on. A run is a
script handed to an interpreter inside bubblewrap (bwrap). What the box is:

- No network at all: its own network namespace with nothing in it, so not even this machine's
  loopback (the gateway, the model server) can be reached from inside.
- No view of the machine's files: it sees /usr read-only (the installed programs), a work folder of
  its own chat at /work, the skills folder read-only at /skills, and an empty /tmp. No home folder,
  no /etc beyond four harmless files, no other chat's work folder.
- No privileges: every capability dropped, a fresh user namespace it cannot nest further, its own
  process list, and nothing writable but /work and /tmp.
- Limits: wall-clock time, memory and number of processes (a systemd scope, when the user's systemd
  is there), file size, and what the work folder may hold. Over a limit the run is killed.

It is a box made of Linux namespaces, not a virtual machine: what is inside still talks to this
machine's kernel. Getting out would take a kernel bug.
"""

import collections
import os
import secrets
import shutil
import signal
import subprocess
import threading
import time
from pathlib import Path

LANGUAGES = (  # name the model uses, what the app shows, interpreter, script name
    ("python", "Python", "/usr/bin/python3", "main.py"),
    ("bash", "Bash", "/usr/bin/bash", "main.sh"),
    ("javascript", "JavaScript", "/usr/bin/node", "main.js"),
)
HEAD_BYTES = 48 * 1024  # of a run's output, the start and the end are kept
TAIL_BYTES = 16 * 1024
MODEL_CHARS = 12_000  # what the model is given of it
MAX_PROCESSES = 128
POLL = 0.2


class SandboxError(Exception):
    pass


class Sandbox:
    def __init__(self, cfg):
        self.enabled = bool(cfg.get("code"))
        self.timeout = max(1, int(cfg.get("code_timeout") or 60))
        self.memory_mb = max(64, int(cfg.get("code_memory_mb") or 2048))
        self.disk_mb = max(1, int(cfg.get("code_disk_mb") or 256))
        self.root = Path(cfg["data_dir"]) / "work"
        self.skills_dir = Path(cfg.get("skills_dir") or "")
        self.bwrap = shutil.which("bwrap")
        self.prlimit = shutil.which("prlimit")
        self.systemd_run = shutil.which("systemd-run")
        self.scope = False  # whether runs can be put in a systemd scope (memory and process limits)
        self.languages = {name: (label, path, script) for name, label, path, script in LANGUAGES if os.access(path, os.X_OK)}
        self.problem = None  # why code cannot be run here although it is turned on
        if self.enabled:
            self._check()

    @property
    def available(self):
        return self.enabled and self.problem is None

    def describe(self):
        """One line for the app about what a run is allowed."""
        names = ", ".join(label for label, _, _ in self.languages.values())
        memory = f"{self.memory_mb} MB" if self.scope else "memory not limited"
        return f"{names} · no network, no access to your files · {self.timeout} s, {memory}"

    # ---- the box ---------------------------------------------------------------------------
    def _check(self):
        if not self.bwrap:
            self.problem = "bubblewrap (bwrap) is not installed"
            return
        if not self.languages:
            self.problem = "no interpreter was found under /usr/bin"
            return
        try:
            self.root.mkdir(parents=True, exist_ok=True)
            os.chmod(self.root, 0o700)
            etc = self.root / ".etc"
            etc.mkdir(exist_ok=True)
            (etc / "passwd").write_text("user:x:1000:1000:user:/work:/usr/bin/bash\n")
            (etc / "group").write_text("user:x:1000:\n")
            probe = self.root / ".probe"
            probe.mkdir(exist_ok=True)
        except OSError as exc:
            self.problem = f"the work folder cannot be made ({exc.strerror})"
            return
        try:
            done = subprocess.run(self._box(probe) + ["/usr/bin/true"], stdin=subprocess.DEVNULL,
                                  capture_output=True, timeout=20)
        except (OSError, subprocess.TimeoutExpired) as exc:
            self.problem = f"bubblewrap could not be started ({type(exc).__name__})"
            return
        if done.returncode != 0:
            said = done.stderr.decode("utf-8", "replace").strip().splitlines()
            self.problem = "bubblewrap cannot make the box here" + (f" ({said[-1][:160]})" if said else "")
            return
        if self.systemd_run:
            try:
                done = subprocess.run(self._scope("probe-" + secrets.token_hex(4)) + ["/usr/bin/true"],
                                      stdin=subprocess.DEVNULL, capture_output=True, timeout=20)
                self.scope = done.returncode == 0
            except (OSError, subprocess.TimeoutExpired):
                self.scope = False

    def _scope(self, unit):
        return [self.systemd_run, "--user", "--scope", "--quiet", "--collect", "--unit", unit,
                "-p", f"MemoryMax={self.memory_mb}M", "-p", "MemorySwapMax=0", "-p", f"TasksMax={MAX_PROCESSES}",
                "-p", "OOMPolicy=kill", "--"]  # over the memory limit the whole run goes, not one process of it

    def _box(self, work):
        cmd = [self.bwrap, "--unshare-user", "--unshare-all", "--disable-userns", "--die-with-parent", "--new-session",
               "--cap-drop", "ALL", "--uid", "1000", "--gid", "1000", "--hostname", "box", "--clearenv",
               "--setenv", "PATH", "/usr/local/bin:/usr/bin", "--setenv", "HOME", "/work", "--setenv", "LANG", "C.UTF-8",
               "--setenv", "TMPDIR", "/tmp", "--setenv", "TERM", "dumb", "--setenv", "NO_COLOR", "1",
               "--setenv", "PYTHONUNBUFFERED", "1", "--setenv", "PYTHONDONTWRITEBYTECODE", "1",
               "--ro-bind", "/usr", "/usr"]
        for name in ("bin", "sbin", "lib", "lib64"):
            path = Path("/") / name
            if path.is_symlink():
                cmd += ["--symlink", os.readlink(path), str(path)]
            elif path.is_dir():
                cmd += ["--ro-bind", str(path), str(path)]
        etc = self.root / ".etc"
        cmd += ["--ro-bind", str(etc / "passwd"), "/etc/passwd", "--ro-bind", str(etc / "group"), "/etc/group",
                "--ro-bind-try", "/etc/ld.so.cache", "/etc/ld.so.cache", "--ro-bind-try", "/etc/localtime", "/etc/localtime",
                "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp", "--bind", str(work), "/work", "--chdir", "/work"]
        if self.skills_dir.is_dir():
            cmd += ["--ro-bind", str(self.skills_dir), "/skills"]
        # what is left of / is an empty in-memory folder; nothing is to be written there either
        return cmd + ["--remount-ro", "/", "--"]

    # ---- a chat's work folder --------------------------------------------------------------
    # Code in the box can leave anything in the folder, links to places outside it included. So
    # nothing here follows a link: a folder that is one is replaced, a file is opened with O_NOFOLLOW.
    def folder(self, chat_id):
        return self.root / chat_id

    def forget(self, chat_id):
        """A chat was deleted: its work folder goes with it."""
        path = self.folder(chat_id)
        if path.is_symlink() or path.exists():
            shutil.rmtree(path, ignore_errors=True)

    @staticmethod
    def _plain_dir(path):
        if path.is_symlink() or (path.exists() and not path.is_dir()):
            path.unlink()
        path.mkdir(mode=0o700, exist_ok=True)

    @staticmethod
    def _write(path, text):
        if path.is_symlink() or path.is_dir():
            if path.is_dir() and not path.is_symlink():
                shutil.rmtree(path)
            else:
                path.unlink()
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as fh:
            fh.write(text)

    @staticmethod
    def _size(path):
        total = 0
        for base, _dirs, files in os.walk(path):
            for name in files:
                try:
                    total += os.lstat(os.path.join(base, name)).st_size
                except OSError:
                    pass
        return total

    def _attached(self, work, files):
        """The text files attached in the chat, readable by the code as /work/attached/<name>."""
        if not files:
            return
        folder = work / "attached"
        self._plain_dir(folder)
        used = set()
        for item in files:
            name = "".join(ch if ch.isalnum() or ch in "._- " else "_" for ch in os.path.basename(item.get("name") or "file"))
            name = name.strip(". ")[:100] or "file"
            while name in used:
                name = "_" + name
            used.add(name)
            self._write(folder / name, item.get("text") or "")

    # ---- a run -----------------------------------------------------------------------------
    def run(self, chat_id, language, code, files=(), cancel=None):
        """Runs code and returns {"text": what the model reads, "out": the output, "error": why it was cut short}.

        Raises SandboxError when it could not be run at all.
        """
        if not self.available:
            raise SandboxError(self.problem or "running code is turned off on this server")
        if language not in self.languages:
            raise SandboxError(f"there is no {language!r} here; use one of: {', '.join(self.languages)}")
        _label, interpreter, script = self.languages[language]
        work = self.folder(chat_id)
        try:
            work.mkdir(parents=True, exist_ok=True)
            os.chmod(work, 0o700)
            self._plain_dir(work / ".run")
            self._write(work / ".run" / script, code)
            self._attached(work, files)
        except OSError as exc:
            raise SandboxError(f"the work folder could not be prepared ({exc.strerror})") from None

        limit = self.disk_mb * 1024 * 1024
        cmd = []
        unit = None
        if self.scope:
            unit = "qwen-chat-run-" + secrets.token_hex(6)
            cmd += self._scope(unit)
        if self.prlimit:
            cmd += [self.prlimit, f"--fsize={limit}", "--core=0", "--nofile=1024", "--"]
        cmd += self._box(work) + [interpreter, f"/work/.run/{script}"]

        began = time.monotonic()
        try:
            proc = subprocess.Popen(cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                    start_new_session=True, cwd="/")
        except OSError as exc:
            raise SandboxError(f"the box could not be started ({type(exc).__name__})") from None
        head, tail, total = bytearray(), collections.deque(), [0]

        def drain():
            kept = 0
            while True:
                chunk = proc.stdout.read1(65536)
                if not chunk:
                    return
                total[0] += len(chunk)
                room = HEAD_BYTES - len(head)
                if room > 0:
                    head.extend(chunk[:room])
                    chunk = chunk[room:]
                if chunk:
                    tail.append(chunk)
                    kept += len(chunk)
                    while kept - len(tail[0]) >= TAIL_BYTES:
                        kept -= len(tail.popleft())

        reader = threading.Thread(target=drain, daemon=True)
        reader.start()
        cut = None  # why the run was killed
        checked = 0.0
        while proc.poll() is None:
            now = time.monotonic()
            if cancel is not None and cancel.is_set():
                cut = "stopped"
            elif now - began > self.timeout:
                cut = f"it was stopped after {self.timeout} seconds, the time limit"
            elif now - checked > 0.5:
                checked = now
                if self._size(work) > limit:
                    cut = f"it was stopped because the work folder grew past {self.disk_mb} MB; the folder was emptied"
            if cut:
                self._kill(proc, unit)
                break
            time.sleep(POLL)
        try:
            proc.wait(10)
        except subprocess.TimeoutExpired:
            self._kill(proc, unit)
        reader.join(5)
        proc.stdout.close()
        if unit:  # nothing of the run may stay behind
            subprocess.run(["systemctl", "--user", "stop", unit + ".scope"], stdin=subprocess.DEVNULL,
                           capture_output=True, timeout=20, check=False)
        took = time.monotonic() - began
        if cut and "work folder" in cut:
            shutil.rmtree(work, ignore_errors=True)
        if cut == "stopped":
            return {"text": "", "out": "", "error": "stopped", "stopped": True}

        output = head.decode("utf-8", "replace")
        rest = b"".join(tail).decode("utf-8", "replace")
        left_out = total[0] - len(head) - sum(len(chunk) for chunk in tail)
        if rest:
            output += (f"\n[... {left_out} bytes of output left out ...]\n" if left_out > 0 else "") + rest
        output = output.replace("\x00", "").rstrip()
        code_ = proc.returncode
        if cut:
            status = cut[0].upper() + cut[1:] + "."
        elif code_ == -signal.SIGKILL or code_ == 128 + signal.SIGKILL:
            status = f"Killed after {took:.1f} s (most likely over the memory limit of {self.memory_mb} MB)."
            cut = "it was killed, most likely for using too much memory"
        else:
            status = f"Exit code {code_}, {took:.1f} s."
        for_model = output
        if len(for_model) > MODEL_CHARS:
            keep = MODEL_CHARS // 3
            for_model = (for_model[:MODEL_CHARS - keep].rstrip() + "\n[... output left out ...]\n" + for_model[-keep:].lstrip())
        return {
            "text": status + "\n" + (for_model or "(no output)"),
            "out": status + ("\n" + output if output else ""),
            "error": cut,
        }

    @staticmethod
    def _kill(proc, unit):
        try:
            os.killpg(proc.pid, signal.SIGKILL)  # bwrap; what is inside dies with it (--die-with-parent)
        except OSError:
            pass
        if unit:
            subprocess.run(["systemctl", "--user", "kill", "--signal=KILL", unit + ".scope"], stdin=subprocess.DEVNULL,
                           capture_output=True, timeout=20, check=False)
