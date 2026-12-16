"""State of the model server, and starting or stopping it through the launcher."""

import http.client
import os
import shutil
import subprocess
import threading
import time
from pathlib import Path

MODE_BY_CONTEXT = {32768: "short", 73728: "everyday", 145408: "desk", 131072: "full"}
OUTPUT_KEEP = 6000


def read_vram():
    """(used_MiB, total_MiB) of the graphics card with the most memory, or None."""
    best = None
    for total_file in Path("/sys/class/drm").glob("card[0-9]*/device/mem_info_vram_total"):
        try:
            total = int(total_file.read_text())
            used = int((total_file.parent / "mem_info_vram_used").read_text())
        except (OSError, ValueError):
            continue
        if best is None or total > best[1]:
            best = (used, total)
    if best is None:
        return None
    return {"used": best[0] // 1048576, "total": best[1] // 1048576}


class Model:
    def __init__(self, cfg, upstream):
        self.cfg = cfg
        self.upstream = upstream
        self.lock = threading.Lock()
        self.job = None  # {"action", "mode", "started", "output", "running", "code"}

    # ---- status ----------------------------------------------------------------------------
    def status(self, slots=False):
        """What the app shows about the model. `slots` also asks whether it is answering a request right now.

        Only /health and /props are asked as a matter of course: llama-server answers those without
        waking a model that sleeps and without counting them as use. /slots does both, so a client
        that polls the status would otherwise keep the model from ever going to sleep.
        """
        out = {"state": "down", "control": bool(self.cfg["model_control"]), "modes": list(self.cfg["modes"])}
        try:
            code, _ = self.upstream.get_json("/health", timeout=1.5)
            out["state"] = "ready" if code == 200 else "loading"
        except (OSError, http.client.HTTPException):
            self.upstream.forget_props()
        if out["state"] == "ready":
            props = self.upstream.props() or {}
            settings = props.get("default_generation_settings") or {}
            n_ctx = settings.get("n_ctx")
            if n_ctx:
                out["n_ctx"] = n_ctx
                out["mode"] = MODE_BY_CONTEXT.get(n_ctx)
            caps = props.get("chat_template_caps") or {}
            levels = caps.get("reasoning_effort_levels")
            if isinstance(levels, list):
                out["efforts"] = [str(level) for level in levels]
            props = self.upstream.props(max_age=1.0) or props
            if props.get("is_sleeping"):
                out["sleeping"] = True  # unloaded after being idle; the next message loads it again
            elif slots:
                try:
                    code, slots = self.upstream.get_json("/slots", timeout=1.5)
                    if code == 200 and isinstance(slots, list):
                        out["busy"] = any(slot.get("is_processing") for slot in slots)
                except (OSError, http.client.HTTPException):
                    pass
        vram = read_vram()
        if vram:
            out["vram"] = vram
        with self.lock:
            if self.job:
                job = dict(self.job)
                job["age"] = round(time.time() - job["started"])
                out["job"] = job
                if job["running"] and job["action"] == "start" and out["state"] != "ready":
                    out["state"] = "starting"
        return out

    # ---- start / stop ----------------------------------------------------------------------
    def _env(self):
        env = dict(os.environ)
        env["QWEN_STACK_NO_UI"] = "1"
        if self.upstream.port != 8081:
            env["QWEN_STACK_PORT"] = str(self.upstream.port)
        home_bin = str(Path.home() / ".local/bin")
        if home_bin not in env.get("PATH", "").split(":"):
            env["PATH"] = home_bin + ":" + env.get("PATH", "/usr/local/bin:/usr/bin:/bin")
        return env

    def _check(self):
        if not self.cfg["model_control"]:
            raise PermissionError("Starting and stopping the model from here is turned off.")
        if not os.access(self.cfg["launcher"], os.X_OK):
            raise FileNotFoundError("The launcher was not found.")
        if self.job and self.job["running"]:
            raise RuntimeError("The model is already being started or stopped.")

    def start(self, mode, replace=False):
        if mode not in self.cfg["modes"]:
            raise ValueError("Unknown mode.")
        with self.lock:
            self._check()
            self.job = {"action": "start", "mode": mode, "started": time.time(), "output": "", "running": True,
                        "code": None}
            job = self.job
        threading.Thread(target=self._run_start, args=(job, mode, replace), name="model-start", daemon=True).start()

    def stop(self):
        with self.lock:
            self._check()
            self.job = {"action": "stop", "mode": None, "started": time.time(), "output": "", "running": True,
                        "code": None}
            job = self.job
        threading.Thread(target=self._run_stop, args=(job,), name="model-stop", daemon=True).start()

    def _run_stop(self, job):
        code = self._run(job, [self.cfg["launcher"], "--stop"], scope=False)
        self._finish(job, code)

    def _run_start(self, job, mode, replace):
        if replace:
            code = self._run(job, [self.cfg["launcher"], "--stop"], scope=False)
            if code != 0:
                self._finish(job, code)
                return
        code = self._run(job, [self.cfg["launcher"], f"--{mode}"], scope=True)
        self._finish(job, code)

    def _finish(self, job, code):
        self.upstream.forget_props()
        with self.lock:
            job["code"] = code
            job["running"] = False

    def _run(self, job, command, scope):
        # The launcher leaves llama-server running in the background. A systemd scope keeps that
        # server out of this service's process group, so restarting the gateway does not stop the model.
        if scope and shutil.which("systemd-run") and os.environ.get("XDG_RUNTIME_DIR"):
            unit = f"qwen-llama-{int(time.time())}"
            command = ["systemd-run", "--user", "--scope", "--quiet", "--collect", f"--unit={unit}", "--", *command]
        try:
            proc = subprocess.Popen(
                command,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                env=self._env(),
                start_new_session=True,
            )
        except OSError as exc:
            self._append(job, f"could not run the launcher: {exc}\n")
            return 127
        while True:
            chunk = proc.stdout.read1(4096)
            if not chunk:
                break
            self._append(job, chunk.decode("utf-8", "replace"))
        return proc.wait()

    def _append(self, job, text):
        with self.lock:
            job["output"] = (job["output"] + text)[-OUTPUT_KEEP:]
